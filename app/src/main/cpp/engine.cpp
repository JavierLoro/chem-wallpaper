// engine.cpp — Motor de química de partículas para wallpaper Android.
// Toda la simulación vive aquí; Kotlin solo renderiza y pasa eventos.
// Contrato de hilos: TODAS las funciones JNI se llaman bajo el mismo lock
// en Kotlin (ver ChemWallpaperService), así que no hay sincronización aquí.

#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <random>
#include <unordered_map>
#include <vector>

namespace {

// ── Especies ────────────────────────────────────────────────
// El orden DEBE coincidir con SPECIES_LABELS/COLORS en Kotlin.
enum Species : int {
    H, O, C, N, Na, Cl,                     // base (0..5)
    H2, O2, N2, CO, CH2, NH2,               // intermedios (6..11)
    H2O, H2O2, CO2, NaCl, CH4, NH3, HCl,    // finales (12..18)
    SPECIES_COUNT
};

constexpr float MASS[SPECIES_COUNT] = {
    1, 16, 12, 14, 23, 35,        // H O C N Na Cl
    2, 32, 28, 28, 14, 16,        // H2 O2 N2 CO CH2 NH2
    18, 34, 44, 58, 16, 17, 36    // H2O H2O2 CO2 NaCl CH4 NH3 HCl
};

// Tiempo de vida antes de descomponerse (<=0 → estable)
constexpr float UNSTABLE_AFTER[SPECIES_COUNT] = {
    0,0,0,0,0,0, 0,0,0,0,0,0, 0, 3.5f, 0,0,0,0,0
};

constexpr int   BASE_SPECIES[]  = { H, O, C, N, Na, Cl };
constexpr float BASE_WEIGHTS[]  = { 3.f, 3.f, 2.f, 1.5f, 1.f, 1.f };
constexpr int   BASE_COUNT      = 6;

// ── Reacciones ──────────────────────────────────────────────
enum Effect : int {
    FX_RING = 0, FX_FLASH = 1, FX_POP = 2, FX_BOOM = 3,
    FX_SHOCK = 4   // onda expansiva que cruza toda la pantalla
};

struct Reaction { int product; int effect; int extra; }; // extra: -1 = nada

inline int key(int a, int b) { return a <= b ? a * 100 + b : b * 100 + a; }

const std::unordered_map<int, Reaction> REACTIONS = {
    { key(H,  H),   { H2,   FX_FLASH, -1  } },
    { key(O,  O),   { O2,   FX_FLASH, -1  } },
    { key(N,  N),   { N2,   FX_FLASH, -1  } },
    { key(H2, O),   { H2O,  FX_FLASH, -1  } },
    { key(H2, O2),  { H2O2, FX_FLASH, -1  } },
    { key(C,  O),   { CO,   FX_FLASH, -1  } },
    { key(CO, O),   { CO2,  FX_FLASH, -1  } },
    { key(C,  O2),  { CO2,  FX_FLASH, -1  } },
    { key(Na, Cl),  { NaCl, FX_FLASH, -1  } },
    { key(H2, N),   { NH2,  FX_FLASH, -1  } },
    { key(H,  NH2), { NH3,  FX_FLASH, -1  } },
    { key(C,  H2),  { CH2,  FX_FLASH, -1  } },
    { key(CH2,H2),  { CH4,  FX_FLASH, -1  } },
    { key(H,  Cl),  { HCl,  FX_FLASH, -1  } },
    { key(CH4,O2),  { CO2,  FX_BOOM,  H2O } },  // ¡combustión!
};

// Descomposición de inestables: H2O2 → H2O + O
struct Decompose { int product; int extra; };
const std::unordered_map<int, Decompose> DECOMPOSE = {
    { H2O2, { H2O, O } },
};

// Terminalidad DERIVADA de la tabla: una especie es terminal si no aparece
// nunca como reactivo. Así añadir una reacción no obliga a tocar ninguna lista
// aparte (pero ojo: añadir una que consuma H2O haría que el H2O dejara de
// desvanecerse solo). Static local para no depender del orden de inicialización
// respecto a REACTIONS.
struct SpeciesFlags {
    bool reactant[SPECIES_COUNT] = {};
    bool base[SPECIES_COUNT] = {};
    SpeciesFlags() {
        for (const auto& kv : REACTIONS) {
            reactant[kv.first / 100] = true;
            reactant[kv.first % 100] = true;
        }
        for (int i = 0; i < BASE_COUNT; i++) base[BASE_SPECIES[i]] = true;
    }
};

inline const SpeciesFlags& flags() {
    static const SpeciesFlags f;   // se construye en el primer uso
    return f;
}
inline bool isTerminal(int s) { return !flags().reactant[s]; }
inline bool isBase(int s)     { return flags().base[s]; }

// ── Parámetros ──────────────────────────────────────────────
constexpr int   MAX_PARTICLES     = 150;
constexpr float DRAG_K            = 0.35f;   // fricción (flotar)
constexpr float FLOAT_JITTER      = 14.f;    // deriva browniana (px/s²·frame)
constexpr float REACT_PROB        = 0.85f;   // prob. de reacción al chocar
constexpr float SPRING_K          = 18.f;    // muelle del arrastre
constexpr float FADE_TIME         = 0.6f;    // desvanecido al agitar
constexpr float BORN_TIME         = 0.3f;    // animación de nacimiento
constexpr float TERMINAL_TTL      = 25.f;    // vida de lo que ya no puede reaccionar
constexpr int   MAX_PER_SPECIES   = 10;      // tope por especie (no aplica a átomos base)
constexpr float CULL_INTERVAL     = 2.f;     // cada cuánto se revisa la acumulación
constexpr float SPAWN_GRACE       = 0.5f;    // inmunidad al nacer por toque
// Radio del anillo de aparición. Dimensionado para que en el peor caso
// (n=5 + jitter angular máximo) la cuerda entre vecinas (~33 dp) supere la
// suma de radios más grande posible (Cl+Cl ≈ 31 dp): nacen sin solaparse.
constexpr float SPAWN_RING        = 40.f;

// ── Cinemática ──────────────────────────────────────────────
// Las reacciones espectaculares (combustión y descomposición) no ocurren en el
// acto: se retienen los reactivos, se ralentiza TODA la simulación, tiemblan, y
// al final se ejecuta la reacción. Solo puede haber una cinemática a la vez; si
// llega otra mientras tanto, esa reacción ocurre al instante como siempre.
enum CineKind : int { CINE_NONE = 0, CINE_BOOM = 1, CINE_POP = 2 };

constexpr float CINE_ANTICIPATION = 0.45f;  // foco + slow-mo + temblor
constexpr float CINE_TOTAL        = 1.2f;   // duración completa
constexpr float CINE_SLOW_MIN     = 0.15f;  // tiempo simulado al final de la anticipación
constexpr float CINE_SLOW_CLIMAX  = 0.30f;  // al detonar; vuelve a 1 al terminar
constexpr float CINE_SHAKE        = 5.f;    // amplitud máx. del temblor (dp)
constexpr float CINE_HOLE_FAR     = 320.f;  // radio del claro de la viñeta (dp)
constexpr float CINE_HOLE_NEAR    = 110.f;
constexpr float BOOM_PUSH         = 300.f;  // empuje de la onda expansiva (dp/s)

// ── Estado ──────────────────────────────────────────────────
struct Particle {
    float x, y, vx, vy, r;
    int   species;
    float age, born, fading;
    float grace;   // >0 → no colisiona ni reacciona todavía (interno, no cruza JNI)
    float idle;    // tiempo sin que el usuario la toque; manda en la limpieza
    int   id;      // estable entre frames: el swap-remove mueve los índices
    bool  held;    // retenida por la cinemática: ni se integra ni choca
    bool  dead;
};

struct Cine {
    int   kind = CINE_NONE;
    float t = 0;                // avanza en tiempo REAL, no en tiempo simulado
    float x = 0, y = 0;         // punto de foco
    int   idA = -1, idB = -1;   // reactivos retenidos
    float ax = 0, ay = 0;       // anclas del temblor
    float bx = 0, by = 0;
    bool  fired = false;        // el clímax ya se ejecutó
};

struct FxEvent { int type; float x, y, t, dur; int species; };

struct Engine {
    float w = 1080, h = 1920, density = 2.75f;
    bool  dragAlwaysReacts = true;   // configurable desde ajustes (JNI)
    std::vector<Particle> ps;
    std::vector<FxEvent>  fx;
    std::mt19937 rng{std::random_device{}()};
    int   dragIdx = -1;         // índice de partícula arrastrada (-1 = no)
    float dragX = 0, dragY = 0;
    Cine  cine;
    int   nextId = 1;
    float cullTimer = 0;

    float rnd() { return std::uniform_real_distribution<float>(0.f, 1.f)(rng); }
    float px(float logical) const { return logical * density; } // dp → px

    float radiusOf(int s) const {
        return (7.f + std::cbrt(MASS[s]) * 2.6f) * density;
    }

    int spawn(int species, float x, float y, float vx, float vy) {
        if ((int)ps.size() >= MAX_PARTICLES) return -1;
        float r = radiusOf(species);
        // Dentro de la pantalla ya al nacer: si no, el clamp de bordes de
        // step() apilaría varias en la misma coordenada del borde.
        x = std::min(std::max(x, r), w - r);
        y = std::min(std::max(y, r), h - r);
        ps.push_back({ x, y, vx, vy, r, species, 0, 0, 0, 0, 0, nextId++, false, false });
        return (int)ps.size() - 1;
    }

    int indexOf(int id) const {
        if (id < 0) return -1;
        for (size_t i = 0; i < ps.size(); i++)
            if (ps[i].id == id && !ps[i].dead) return (int)i;
        return -1;
    }

    int pickBase() {
        float total = 0;
        for (int i = 0; i < BASE_COUNT; i++) total += BASE_WEIGHTS[i];
        float r = rnd() * total;
        for (int i = 0; i < BASE_COUNT; i++) {
            r -= BASE_WEIGHTS[i];
            if (r <= 0) return BASE_SPECIES[i];
        }
        return H;
    }

    // Las partículas de un toque nacen repartidas en un anillo (no apiladas en
    // el punto exacto) y con inmunidad SPAWN_GRACE: así se ven los átomos
    // sueltos y las combinaciones llegan después, al chocar de verdad.
    void tap(float x, float y) {
        int n = 3 + (int)(rnd() * 3);
        float base = rnd() * 6.2831853f;
        float ring = px(SPAWN_RING);
        for (int i = 0; i < n; i++) {
            float ang = base + i * (6.2831853f / n) + (rnd() - .5f) * .4f;
            float ca = std::cos(ang), sa = std::sin(ang);
            float speed = px(60 + rnd() * 120);
            int idx = spawn(pickBase(), x + ca * ring, y + sa * ring,
                            ca * speed, sa * speed);
            if (idx >= 0) ps[idx].grace = SPAWN_GRACE;
        }
        fx.push_back({ FX_RING, x, y, 0, 0.45f, -1 });
    }

    bool dragStart(float x, float y) {
        float grab = px(12);
        for (int i = (int)ps.size() - 1; i >= 0; i--) {
            Particle& p = ps[i];
            if (p.dead || p.fading > 0 || p.held) continue;
            float dx = p.x - x, dy = p.y - y;
            float rr = p.r + grab;
            if (dx * dx + dy * dy < rr * rr) {
                dragIdx = i; dragX = x; dragY = y;
                p.grace = 0;  // arrastrar es intencionado: no espera la gracia
                p.idle = 0;   // manosearla le renueva la vida
                return true;
            }
        }
        return false;
    }
    void dragMove(float x, float y) { dragX = x; dragY = y; }
    void dragEnd() {
        // Sin esto, soltar un compuesto viejo lo desvanecería en la cara del
        // usuario: su idle no ha corrido mientras lo tenía cogido, pero el
        // frame siguiente volvería a contar desde donde estaba.
        if (dragIdx >= 0 && dragIdx < (int)ps.size()) ps[dragIdx].idle = 0;
        dragIdx = -1;
    }

    /** Limpieza por acumulación: si sobran de una especie, se van los más
     *  viejos. Los átomos base quedan fuera: son la materia prima del toque. */
    void cullOverflow() {
        int count[SPECIES_COUNT] = {};
        for (const auto& p : ps)
            if (!p.dead && p.fading <= 0 && !isBase(p.species)) count[p.species]++;

        for (int s = 0; s < SPECIES_COUNT; s++) {
            for (int excess = count[s] - MAX_PER_SPECIES; excess > 0; excess--) {
                int best = -1; float bestIdle = -1.f;
                for (size_t i = 0; i < ps.size(); i++) {
                    const Particle& p = ps[i];
                    if (p.dead || p.fading > 0 || p.held || p.species != s) continue;
                    if ((int)i == dragIdx) continue;
                    if (p.idle > bestIdle) { bestIdle = p.idle; best = (int)i; }
                }
                if (best < 0) break;
                ps[best].fading = FADE_TIME;
            }
        }
    }

    void shake() {
        cineCancel();
        for (auto& p : ps) if (p.fading <= 0) p.fading = FADE_TIME;
        dragIdx = -1;
    }

    // ── Director cinemático ─────────────────────────────────
    void cineCancel() {
        for (auto& p : ps) p.held = false;
        cine = Cine{};
    }

    bool cineStart(int kind, float x, float y, int idA, int idB) {
        if (cine.kind != CINE_NONE) return false;
        cine = Cine{};
        cine.kind = kind; cine.x = x; cine.y = y;
        cine.idA = idA;   cine.idB = idB;
        const int ids[2] = { idA, idB };
        for (int id : ids) {
            int k = indexOf(id);
            if (k < 0) continue;
            Particle& p = ps[k];
            p.held = true;
            p.vx = p.vy = 0;
            // Si el dedo la tenía cogida, soltarla: las retenidas no se integran
            // y el muelle del arrastre se quedaría mudo.
            if (dragIdx == k) dragIdx = -1;
            if (id == idA) { cine.ax = p.x; cine.ay = p.y; }
            else           { cine.bx = p.x; cine.by = p.y; }
        }
        return true;
    }

    /** Escala del tiempo simulado: 1 = normal. El director corre aparte. */
    float cineTimeScale() const {
        if (cine.kind == CINE_NONE) return 1.f;
        if (cine.t < CINE_ANTICIPATION) {
            float k = cine.t / CINE_ANTICIPATION;
            k = k * k * (3 - 2 * k);                    // smoothstep
            return 1.f + (CINE_SLOW_MIN - 1.f) * k;
        }
        float k = (cine.t - CINE_ANTICIPATION) / (CINE_TOTAL - CINE_ANTICIPATION);
        if (k > 1) k = 1;
        return CINE_SLOW_CLIMAX + (1.f - CINE_SLOW_CLIMAX) * k * k;
    }

    /** Intensidad de la viñeta (0..1). */
    float cineFocus() const {
        if (cine.kind == CINE_NONE) return 0.f;
        if (cine.t < CINE_ANTICIPATION) {
            float k = cine.t / CINE_ANTICIPATION;
            return k * k * (3 - 2 * k);
        }
        float k = (cine.t - CINE_ANTICIPATION) / (CINE_TOTAL - CINE_ANTICIPATION);
        if (k < .25f) return 1.f;                        // se mantiene un instante
        float f = 1.f - (k - .25f) / .75f;
        return f < 0 ? 0.f : f;
    }

    /** Radio del claro de la viñeta, en px: se cierra y luego se abre de golpe. */
    float cineHole() const {
        if (cine.kind == CINE_NONE) return 0.f;
        if (cine.t < CINE_ANTICIPATION) {
            float k = cine.t / CINE_ANTICIPATION;
            k = k * k * (3 - 2 * k);
            return px(CINE_HOLE_FAR + (CINE_HOLE_NEAR - CINE_HOLE_FAR) * k);
        }
        float k = (cine.t - CINE_ANTICIPATION) / (CINE_TOTAL - CINE_ANTICIPATION);
        return px(CINE_HOLE_NEAR + (CINE_HOLE_FAR * 3.f - CINE_HOLE_NEAR) * k);
    }

    void shockwave(float x, float y) {
        float maxR = std::sqrt(w * w + h * h);   // toda la pantalla
        for (auto& q : ps) {
            if (q.dead || q.held) continue;
            float dx = q.x - x, dy = q.y - y;
            float d = std::sqrt(dx * dx + dy * dy);
            if (d < 1) d = 1;
            if (d >= maxR) continue;
            float f = px(BOOM_PUSH) * (1 - d / maxR);
            q.vx += dx / d * f; q.vy += dy / d * f;
        }
        fx.push_back({ FX_SHOCK, x, y, 0, .9f, -1 });
    }

    /** Descomposición de un inestable (H2O2 → H2O + O). Invalida ps[i]. */
    void decomposeAt(int i) {
        auto it = DECOMPOSE.find(ps[i].species);
        if (it == DECOMPOSE.end()) return;
        // Copiar antes de spawnear: push_back puede reubicar el vector.
        float x = ps[i].x, y = ps[i].y, vx = ps[i].vx, vy = ps[i].vy;
        int   species = ps[i].species;
        ps[i].dead = true;
        ps[i].held = false;
        if (dragIdx == i) dragIdx = -1;
        int a = spawn(it->second.product, x, y, vx + px(60), vy);
        int b = spawn(it->second.extra,   x, y, vx - px(60), vy);
        if (a >= 0) ps[a].born = BORN_TIME;
        if (b >= 0) ps[b].born = BORN_TIME;
        fx.push_back({ FX_POP, x, y, 0, .5f, species });
    }

    /** Clímax: ejecuta la reacción que se había retenido. */
    void cineFire() {
        cine.fired = true;
        if (cine.kind == CINE_BOOM) {
            int ia = indexOf(cine.idA), ib = indexOf(cine.idB);
            if (ia < 0 || ib < 0) return;
            ps[ia].held = ps[ib].held = false;
            auto it = REACTIONS.find(key(ps[ia].species, ps[ib].species));
            if (it != REACTIONS.end()) react(ia, ib, it->second);
            shockwave(cine.x, cine.y);
        } else if (cine.kind == CINE_POP) {
            int ia = indexOf(cine.idA);
            if (ia < 0) return;
            decomposeAt(ia);
        }
    }

    /** Avanza el director con tiempo REAL (si no, el slow-mo se congelaría). */
    void cineStep(float dt) {
        if (cine.kind == CINE_NONE) return;
        cine.t += dt;

        if (!cine.fired) {
            int ia = indexOf(cine.idA);
            int ib = cine.idB >= 0 ? indexOf(cine.idB) : -1;
            // Un shake del usuario puede haberse llevado los reactivos.
            if (ia < 0 || (cine.idB >= 0 && ib < 0)) { cineCancel(); return; }

            float k = cine.t / CINE_ANTICIPATION;
            if (k > 1) k = 1;
            float amp = px(CINE_SHAKE) * k;
            ps[ia].x = cine.ax + (rnd() - .5f) * 2 * amp;
            ps[ia].y = cine.ay + (rnd() - .5f) * 2 * amp;
            if (ib >= 0) {
                ps[ib].x = cine.bx + (rnd() - .5f) * 2 * amp;
                ps[ib].y = cine.by + (rnd() - .5f) * 2 * amp;
            }
            if (cine.t >= CINE_ANTICIPATION) cineFire();
        }
        if (cine.t >= CINE_TOTAL) cineCancel();
    }

    void react(int ia, int ib, const Reaction& rx) {
        Particle& a = ps[ia];
        Particle& b = ps[ib];
        float x = (a.x + b.x) * .5f, y = (a.y + b.y) * .5f;
        float mA = MASS[a.species], mB = MASS[b.species], m = mA + mB;
        float vx = (a.vx * mA + b.vx * mB) / m;
        float vy = (a.vy * mA + b.vy * mB) / m;
        a.dead = b.dead = true;
        if (dragIdx == ia || dragIdx == ib) dragIdx = -1;

        int ip = spawn(rx.product, x, y, vx, vy);
        if (ip >= 0) ps[ip].born = BORN_TIME;
        if (rx.extra >= 0) {
            float jx = (rnd() - .5f) * px(160), jy = (rnd() - .5f) * px(160);
            int ie = spawn(rx.extra, x, y, -vx + jx, -vy + jy);
            if (ie >= 0) ps[ie].born = BORN_TIME;
        }
        fx.push_back({ rx.effect, x, y, 0, rx.effect == FX_BOOM ? .8f : .4f, rx.product });

        if (rx.effect == FX_BOOM) {
            float radius = px(220);
            for (auto& q : ps) {
                float dx = q.x - x, dy = q.y - y;
                float d = std::sqrt(dx * dx + dy * dy);
                if (d < 1) d = 1;
                if (d < radius) {
                    float f = px(260) * (1 - d / radius);
                    q.vx += dx / d * f; q.vy += dy / d * f;
                }
            }
        }
    }

    void step(float dtReal) {
        // El director va en tiempo real; la simulación, ralentizada.
        cineStep(dtReal);
        const float ts = cineTimeScale();
        const float dt = dtReal * ts;

        // Integración, bordes, arrastre, inestables
        for (size_t i = 0; i < ps.size(); i++) {
            Particle& p = ps[i];
            if (p.dead) continue;
            if (p.held) { p.age += dt; continue; }  // la mueve el director
            p.age += dt;
            if ((int)i != dragIdx) p.idle += dt;
            if (p.born > 0) p.born = std::max(0.f, p.born - dt);
            if (p.grace > 0) p.grace = std::max(0.f, p.grace - dt);
            if (p.fading > 0) {
                p.fading -= dt;
                if (p.fading <= 0) p.dead = true;
                continue;
            }

            // Lo que ya no puede reaccionar se va solo: si no, la pantalla se
            // llena de H2O/CO2 y no queda sitio para química nueva.
            if (isTerminal(p.species) && p.idle > TERMINAL_TTL) {
                p.fading = FADE_TIME;
                continue;
            }

            if ((int)i == dragIdx) {
                // muelle rígido → al soltar conserva la velocidad del gesto
                p.vx = (dragX - p.x) * SPRING_K;
                p.vy = (dragY - p.y) * SPRING_K;
                p.x += p.vx * dt; p.y += p.vy * dt;
            } else {
                // El empujón browniano es por frame, no por segundo: hay que
                // escalarlo también con ts o el slow-mo no se nota (la fricción
                // se debilita con dt y la velocidad se dispararía para compensar).
                p.vx += (rnd() - .5f) * px(FLOAT_JITTER) * ts;
                p.vy += (rnd() - .5f) * px(FLOAT_JITTER) * ts;
                float k = std::exp(-DRAG_K * dt);
                p.vx *= k; p.vy *= k;
                p.x += p.vx * dt; p.y += p.vy * dt;
            }

            if (p.x < p.r)     { p.x = p.r;     p.vx =  std::abs(p.vx) * .9f; }
            if (p.x > w - p.r) { p.x = w - p.r; p.vx = -std::abs(p.vx) * .9f; }
            if (p.y < p.r)     { p.y = p.r;     p.vy =  std::abs(p.vy) * .9f; }
            if (p.y > h - p.r) { p.y = h - p.r; p.vy = -std::abs(p.vy) * .9f; }

            float ttl = UNSTABLE_AFTER[p.species];
            if (ttl > 0 && p.age > ttl - CINE_ANTICIPATION &&
                DECOMPOSE.find(p.species) != DECOMPOSE.end()) {
                // Se avisa con CINE_ANTICIPATION de antelación para que el
                // temblor ocurra ANTES de descomponerse, no después.
                if (cine.kind == CINE_NONE) {
                    cineStart(CINE_POP, p.x, p.y, p.id, -1);
                } else if (p.age > ttl) {
                    decomposeAt((int)i);   // invalida p: no tocarla más
                }
            }
        }

        // Colisiones O(n²): sobra para 150 partículas
        for (size_t i = 0; i < ps.size(); i++) {
            Particle& a = ps[i];
            if (a.dead || a.fading > 0 || a.born > 0 || a.grace > 0 || a.held) continue;
            for (size_t j = i + 1; j < ps.size(); j++) {
                Particle& b = ps[j];
                if (b.dead || b.fading > 0 || b.born > 0 || b.grace > 0 || b.held) continue;
                float dx = b.x - a.x, dy = b.y - a.y;
                float rr = a.r + b.r;
                float d2 = dx * dx + dy * dy;
                if (d2 >= rr * rr || d2 <= 0) continue;

                auto it = REACTIONS.find(key(a.species, b.species));
                if (it != REACTIONS.end()) {
                    bool dragged = (dragIdx == (int)i || dragIdx == (int)j);
                    if ((dragged && dragAlwaysReacts) || rnd() < REACT_PROB) {
                        // La combustión no detona aquí: la retiene el director.
                        if (it->second.effect == FX_BOOM && cine.kind == CINE_NONE) {
                            cineStart(CINE_BOOM, (a.x + b.x) * .5f, (a.y + b.y) * .5f,
                                      a.id, b.id);
                        } else {
                            react((int)i, (int)j, it->second);
                        }
                        break; // 'a' ya no existe (o ha quedado retenida)
                    }
                }

                // rebote elástico 1D sobre la normal
                float d = std::sqrt(d2), nx = dx / d, ny = dy / d;
                float mA = MASS[a.species], mB = MASS[b.species];
                float va = a.vx * nx + a.vy * ny;
                float vb = b.vx * nx + b.vy * ny;
                if (va - vb > 0) {
                    float vaP = (va * (mA - mB) + 2 * mB * vb) / (mA + mB);
                    float vbP = (vb * (mB - mA) + 2 * mA * va) / (mA + mB);
                    a.vx += (vaP - va) * nx; a.vy += (vaP - va) * ny;
                    b.vx += (vbP - vb) * nx; b.vy += (vbP - vb) * ny;
                }
                float overlap = (rr - d) * .5f;
                a.x -= nx * overlap; a.y -= ny * overlap;
                b.x += nx * overlap; b.y += ny * overlap;
            }
        }

        // Purga (recolocando dragIdx si se mueve el índice)
        for (int i = (int)ps.size() - 1; i >= 0; i--) {
            if (!ps[i].dead) continue;
            if (dragIdx == i) dragIdx = -1;
            else if (dragIdx == (int)ps.size() - 1) dragIdx = i; // swap-remove mueve el último aquí
            ps[i] = ps.back();
            ps.pop_back();
        }

        for (int i = (int)fx.size() - 1; i >= 0; i--) {
            fx[i].t += dt;
            if (fx[i].t >= fx[i].dur) { fx[i] = fx.back(); fx.pop_back(); }
        }

        cullTimer += dt;
        if (cullTimer >= CULL_INTERVAL) { cullTimer = 0; cullOverflow(); }
    }
};

Engine* g = nullptr;

} // namespace

// ── JNI ─────────────────────────────────────────────────────
extern "C" {

#define FN(name) JNIEXPORT JNICALL Java_dev_jlc_chemwallpaper_NativeEngine_##name

void FN(init)(JNIEnv*, jclass, jfloat w, jfloat h, jfloat density) {
    if (!g) g = new Engine();
    g->w = w; g->h = h; g->density = density;
    // Una rotación a media cinemática dejaría el foco en coordenadas viejas.
    g->cineCancel();
    // recolocar partículas fuera de rango tras rotación/resize
    for (auto& p : g->ps) {
        if (p.x > w - p.r) p.x = w - p.r;
        if (p.y > h - p.r) p.y = h - p.r;
    }
}

void FN(destroy)(JNIEnv*, jclass) { delete g; g = nullptr; }

void FN(step)(JNIEnv*, jclass, jfloat dt) { if (g) g->step(dt); }

void FN(tap)(JNIEnv*, jclass, jfloat x, jfloat y) { if (g) g->tap(x, y); }

jboolean FN(dragStart)(JNIEnv*, jclass, jfloat x, jfloat y) {
    return (g && g->dragStart(x, y)) ? JNI_TRUE : JNI_FALSE;
}
void FN(dragMove)(JNIEnv*, jclass, jfloat x, jfloat y) { if (g) g->dragMove(x, y); }
void FN(dragEnd)(JNIEnv*, jclass) { if (g) g->dragEnd(); }
void FN(shake)(JNIEnv*, jclass) { if (g) g->shake(); }

void FN(setDragAlwaysReacts)(JNIEnv*, jclass, jboolean v) {
    if (g) g->dragAlwaysReacts = (v == JNI_TRUE);
}

jint FN(particleCount)(JNIEnv*, jclass) { return g ? (jint)g->ps.size() : 0; }

// Empaqueta partículas: stride 8 → [x, y, r, species, born01, fade01, dragged, age]
jint FN(getParticles)(JNIEnv* env, jclass, jfloatArray out) {
    if (!g) return 0;
    jsize cap = env->GetArrayLength(out) / 8;
    jint n = std::min((jint)g->ps.size(), (jint)cap);
    std::vector<float> buf((size_t)n * 8);
    for (jint i = 0; i < n; i++) {
        const Particle& p = g->ps[i];
        float* o = &buf[(size_t)i * 8];
        o[0] = p.x; o[1] = p.y; o[2] = p.r;
        o[3] = (float)p.species;
        o[4] = p.born / BORN_TIME;
        o[5] = p.fading > 0 ? p.fading / FADE_TIME : 1.f;
        o[6] = (g->dragIdx == i) ? 1.f : 0.f;
        o[7] = p.age;
    }
    env->SetFloatArrayRegion(out, 0, n * 8, buf.data());
    return n;
}

// Empaqueta efectos: stride 5 → [type, x, y, progress01, species]
jint FN(getEffects)(JNIEnv* env, jclass, jfloatArray out) {
    if (!g) return 0;
    jsize cap = env->GetArrayLength(out) / 5;
    jint n = std::min((jint)g->fx.size(), (jint)cap);
    std::vector<float> buf((size_t)n * 5);
    for (jint i = 0; i < n; i++) {
        const FxEvent& e = g->fx[i];
        float* o = &buf[(size_t)i * 5];
        o[0] = (float)e.type; o[1] = e.x; o[2] = e.y;
        o[3] = e.t / e.dur;  o[4] = (float)e.species;
    }
    env->SetFloatArrayRegion(out, 0, n * 5, buf.data());
    return n;
}

// Estado de la cinemática: stride 5 → [kind, x, y, focus01, holeR]
// Devuelve kind (0 = ninguna), así que Kotlin ni mira el buffer si no hay.
jint FN(getCine)(JNIEnv* env, jclass, jfloatArray out) {
    if (!g) return 0;
    if (env->GetArrayLength(out) < 5) return 0;
    float buf[5] = {
        (float)g->cine.kind, g->cine.x, g->cine.y,
        g->cineFocus(), g->cineHole()
    };
    env->SetFloatArrayRegion(out, 0, 5, buf);
    return (jint)g->cine.kind;
}

} // extern "C"
