#include "testing/testing.hpp"

#include "traffxml/decoded_location_cache.hpp"

#include "indexer/mwm_set.hpp"

#include "platform/local_country_file.hpp"

#include "geometry/mercator.hpp"

#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace decoded_location_cache_tests
{
using traffxml::DecodedLocationCache;

/// Maps which cover a square of 1 degree whose corner is given by their name, e.g. "50 8".
class TestMwmSet : public MwmSet
{
public:
  MwmId Add(std::string const & name, int64_t version = 1)
  {
    return Register(platform::LocalCountryFile("dir", platform::CountryFile(name), version)).first;
  }

protected:
  std::unique_ptr<MwmInfo> CreateInfo(platform::LocalCountryFile const & file) const override
  {
    auto info = std::make_unique<MwmInfo>();
    auto const & name = file.GetCountryName();
    double const lat = std::stod(name), lon = std::stod(name.substr(name.find(' ')));
    info->m_bordersRect = m2::RectD(mercator::FromLatLon(lat, lon), mercator::FromLatLon(lat + 1, lon + 1));
    info->m_version.SetFormat(version::Format::lastFormat);
    info->m_version.SetSecondsSinceEpoch(file.GetVersion());
    return info;
  }

  std::unique_ptr<MwmValue> CreateValue(MwmInfo & info) const override
  {
    return std::make_unique<MwmValue>(info.GetLocalFile());
  }
};

traffxml::TraffLocation MakeLocation(double lat, double lon)
{
  traffxml::TraffLocation location;
  location.m_from.emplace();
  location.m_from->m_coordinates = {lat, lon};
  location.m_to.emplace();
  location.m_to->m_coordinates = {lat + 0.1, lon + 0.1};
  return location;
}

traffxml::TrafficImpact MakeImpact(traffic::SpeedGroup speedGroup)
{
  traffxml::TrafficImpact impact;
  impact.m_speedGroup = speedGroup;
  return impact;
}

auto const kSlow = MakeImpact(traffic::SpeedGroup::G1);
auto const kClosed = MakeImpact(traffic::SpeedGroup::TempBlock);

traffxml::GlobalSimpleColoring MakeColoring(MwmSet::MwmId const & mwmId, uint32_t segments)
{
  traffxml::GlobalSimpleColoring result;
  for (uint32_t i = 0; i < segments; ++i)
    result[mwmId][{i, 0, 1}] = traffic::SpeedGroup::G1;
  return result;
}

UNIT_TEST(DecodedLocationCache_FindsSameLocation)
{
  TestMwmSet mwmSet;
  auto const mwmId = mwmSet.Add("50 8");
  DecodedLocationCache cache;
  auto const location = MakeLocation(50.5, 8.5);
  auto const coloring = MakeColoring(mwmId, 3);
  TEST(!cache.Find(location, kSlow), ());
  TEST(!cache.Contains(location, kSlow), ());
  cache.Put(location, kSlow, coloring);
  TEST(cache.Contains(location, kSlow), ());
  TEST(!cache.Contains(location, kClosed), ());

  auto entry = cache.Find(location, kSlow);
  TEST(entry, ());
  TEST(entry->m_decoded == coloring, ());
  TEST(entry->m_impact == kSlow, ());

  // The impact does not matter, except for closures.
  entry = cache.Find(location, MakeImpact(traffic::SpeedGroup::G4));
  TEST(entry, ());
  TEST(entry->m_impact == kSlow, ());
  TEST(!cache.Find(location, kClosed), ());

  // Everything the decoder looks at makes a difference.
  std::vector<std::function<void(traffxml::TraffLocation &)>> const changes = {
      [](auto & l) { l.m_from->m_coordinates.m_lat += 1e-6; },
      [](auto & l) { l.m_to.reset(); },
      [](auto & l) { std::swap(l.m_via, l.m_to); },
      [](auto & l) { l.m_at = l.m_from; },
      [](auto & l) { l.m_directionality = traffxml::Directionality::OneDirection; },
      [](auto & l) { l.m_fuzziness = traffxml::Fuzziness::LowRes; },
      [](auto & l) { l.m_ramps = traffxml::Ramps::All; },
      [](auto & l) { l.m_roadClass = traffxml::RoadClass::Motorway; },
      [](auto & l) { l.m_roadRef = "A 3"; },
      [](auto & l) { l.m_roadName = "Street"; },
  };
  for (size_t i = 0; i < changes.size(); ++i)
  {
    auto changed = location;
    changes[i](changed);
    TEST(!cache.Find(changed, kSlow), (i));
  }

  // Other attributes do not.
  auto changed = location;
  changed.m_town = "Town";
  TEST(cache.Find(changed, kSlow), ());
}

UNIT_TEST(DecodedLocationCache_RemembersFailures)
{
  DecodedLocationCache cache;
  cache.Put(MakeLocation(50.5, 8.5), kSlow, {});
  auto const entry = cache.Find(MakeLocation(50.5, 8.5), kSlow);
  TEST(entry, ());
  TEST(entry->m_decoded.empty(), ());
}

UNIT_TEST(DecodedLocationCache_IsBounded)
{
  TestMwmSet mwmSet;
  auto const mwmId = mwmSet.Add("50 8");
  DecodedLocationCache cache(3 /* maxLocations */, 100 /* maxSegments */);
  for (int i = 0; i < 3; ++i)
    cache.Put(MakeLocation(50, 8 + i), kSlow, MakeColoring(mwmId, 10));
  TEST_EQUAL(cache.GetSegmentsCount(), 30, ());
  // Put the same again.
  cache.Put(MakeLocation(50, 8), kSlow, MakeColoring(mwmId, 20));
  TEST_EQUAL(cache.GetLocationsCount(), 3, ());
  TEST_EQUAL(cache.GetSegmentsCount(), 40, ());

  // Used recently: 10 is the oldest one after 9 was looked up.
  TEST(cache.Find(MakeLocation(50, 9), kSlow), ());
  cache.Put(MakeLocation(50, 11), kSlow, {});
  TEST_EQUAL(cache.GetLocationsCount(), 3, ());
  TEST(!cache.Find(MakeLocation(50, 10), kSlow), ());
  TEST(cache.Find(MakeLocation(50, 9), kSlow), ());

  // Too many segments.
  cache.Put(MakeLocation(50, 12), kSlow, MakeColoring(mwmId, 95));
  TEST_LESS_OR_EQUAL(cache.GetSegmentsCount(), 100, ());
  TEST(cache.Find(MakeLocation(50, 12), kSlow), ());
  cache.Put(MakeLocation(50, 13), kSlow, MakeColoring(mwmId, 101));
  TEST_EQUAL(cache.GetSegmentsCount(), 0, ());
}

UNIT_TEST(DecodedLocationCache_NewMaps)
{
  TestMwmSet mwmSet;
  auto const mwmId = mwmSet.Add("50 8");
  DecodedLocationCache cache;
  cache.Put(MakeLocation(50.5, 8.5), kSlow, MakeColoring(mwmId, 1));
  cache.Put(MakeLocation(60.5, 8.5), kSlow, MakeColoring(mwmId, 1));
  cache.Put(MakeLocation(40.5, 8.5), kSlow, {});

  // A map without any relation to the locations.
  cache.OnMapRegistered(mwmSet.Add("30 8"));
  TEST_EQUAL(cache.GetLocationsCount(), 3, ());

  // The location could not be decoded without this map.
  cache.OnMapRegistered(mwmSet.Add("40 8"));
  TEST(!cache.Find(MakeLocation(40.5, 8.5), kSlow), ());
  TEST_EQUAL(cache.GetLocationsCount(), 2, ());

  // A new version: the area of one location, the segments of both.
  cache.OnMapRegistered(mwmSet.Add("50 8", 2 /* version */));
  TEST_EQUAL(cache.GetLocationsCount(), 0, ());
}

UNIT_TEST(DecodedLocationCache_RemovedMap)
{
  TestMwmSet mwmSet;
  auto const mwmId = mwmSet.Add("50 8");
  DecodedLocationCache cache;
  cache.Put(MakeLocation(50.5, 8.5), kSlow, MakeColoring(mwmId, 1));
  mwmSet.Deregister(platform::CountryFile("50 8"));
  TEST(!cache.Find(MakeLocation(50.5, 8.5), kSlow), ());
  TEST_EQUAL(cache.GetLocationsCount(), 0, ());
}
}  // namespace decoded_location_cache_tests
