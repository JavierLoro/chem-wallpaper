cmake_minimum_required(VERSION 3.22.1)
project(chemengine)

add_library(chemengine SHARED engine.cpp)
target_compile_options(chemengine PRIVATE -O2 -fno-exceptions -fno-rtti)
