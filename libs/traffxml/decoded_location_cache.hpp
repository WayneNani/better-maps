#pragma once

#include "traffxml/traff_model.hpp"

#include "indexer/mwm_set.hpp"

#include "geometry/rect2d.hpp"

#include <cstddef>
#include <list>
#include <optional>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace traffxml
{
/**
 * @brief Remembers the segments of locations which were decoded recently, or that a location could not be decoded.
 *
 * Decoding means calculating a route, while sources renew their messages regularly, mostly with the same location.
 * Locations are compared by everything the decoder takes into account, but not by the message they belong to.
 *
 * The least recently used locations are dropped if there are too many of them, or if they have too many segments.
 *
 * This class is not thread-safe.
 */
class DecodedLocationCache
{
public:
  struct Entry
  {
    /** The segments with the speed groups for `m_impact`. Empty if the location could not be decoded. */
    GlobalSimpleColoring m_decoded;
    TrafficImpact m_impact;
  };

  static size_t constexpr kMaxLocations = 5000;
  /** 12 bytes each. */
  static size_t constexpr kMaxSegments = 200000;

  explicit DecodedLocationCache(size_t maxLocations = kMaxLocations, size_t maxSegments = kMaxSegments)
    : m_maxLocations(maxLocations)
    , m_maxSegments(maxSegments)
  {}

  /**
   * @brief Returns what is known about a location.
   *
   * @param location The location.
   * @param impact The impact of the message: closures are decoded differently, i.e. it matters whether it is one.
   * @return The entry, or `std::nullopt` if the location is unknown, or one of its maps is no longer there.
   */
  std::optional<Entry> Find(TraffLocation const & location, TrafficImpact const & impact);

  /** Whether there is an entry, without marking it as used. */
  bool Contains(TraffLocation const & location, TrafficImpact const & impact) const
  {
    return m_index.contains(MakeKey(location, impact));
  }

  void Put(TraffLocation const & location, TrafficImpact const & impact, GlobalSimpleColoring const & decoded);

  /**
   * @brief Drops all locations which may have a different result with this map: those with segments in the same country
   * (i.e. in the previous version), and those whose points are in the area of the map.
   */
  void OnMapRegistered(MwmSet::MwmId const & mwmId);

  size_t GetLocationsCount() const { return m_items.size(); }
  size_t GetSegmentsCount() const { return m_segments; }

private:
  using Segments = std::vector<std::pair<traffic::TrafficInfo::RoadSegmentId, traffic::SpeedGroup>>;

  struct Item
  {
    std::string m_key;
    m2::RectD m_rect;
    TrafficImpact m_impact;
    // A std::map as in GlobalSimpleColoring would take several times the memory.
    std::vector<std::pair<MwmSet::MwmId, Segments>> m_decoded;

    size_t GetSegmentsCount() const;
  };
  using Items = std::list<Item>;

  static std::string MakeKey(TraffLocation const & location, TrafficImpact const & impact);
  void Remove(Items::iterator it);

  size_t const m_maxLocations;
  size_t const m_maxSegments;
  /** The most recently used one is at the front. */
  Items m_items;
  std::unordered_map<std::string, Items::iterator> m_index;
  size_t m_segments = 0;
};
}  // namespace traffxml
