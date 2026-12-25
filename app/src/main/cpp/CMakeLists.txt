cmake_minimum_required(VERSION 3.22.1)
project(acoustic_dsp LANGUAGES CXX)

add_library(acoustic_dsp SHARED acoustic_dsp.cpp)
target_compile_features(acoustic_dsp PRIVATE cxx_std_17)
target_compile_options(acoustic_dsp PRIVATE -O3 -ffast-math -Wall -Wextra)
target_link_libraries(acoustic_dsp log)
