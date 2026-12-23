project(traffxml)

set(SRC
  decoded_location_cache.cpp
  decoded_location_cache.hpp
  traff_decoder.cpp
  traff_decoder.hpp
  traff_model.cpp
  traff_model.hpp
  traff_model_xml.cpp
  traff_model_xml.hpp
  traff_source.cpp
  traff_source.hpp
  traff_storage.cpp
  traff_storage.hpp
)

omim_add_library(${PROJECT_NAME} ${SRC})

target_link_libraries(${PROJECT_NAME}
  pugixml
  coding
)

omim_add_test_subdirectory(traffxml_tests)
