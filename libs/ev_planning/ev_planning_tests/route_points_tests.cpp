#include "testing/testing.hpp"

#include "ev_planning/route_points.hpp"

#include "routing/route.hpp"
#include "routing/segment.hpp"

#include "indexer/mwm_set.hpp"

#include "geometry/point_with_altitude.hpp"

#include <cstdint>
#include <map>
#include <memory>
#include <utility>
#include <vector>

namespace route_points_tests
{
// Segments of (map, feature).
std::vector<routing::RouteSegment> MakeSegments(std::vector<std::pair<routing::NumMwmId, uint32_t>> const & ids)
{
  std::vector<routing::RouteSegment> segments;
  for (auto const & [mwmId, featureId] : ids)
  {
    segments.emplace_back(routing::Segment(mwmId, featureId, 0, true /* forward */), routing::turns::TurnItem(),
                          geometry::PointWithAltitude(), routing::RouteSegment::RoadNameInfo());
    double const position = static_cast<double>(segments.size());
    segments.back().SetDistancesAndTime(position * 100.0, position, position * 10.0);
  }
  return segments;
}

UNIT_TEST(RouteAltitudesCache_LoadsOnlyNewSegments)
{
  std::map<routing::NumMwmId, MwmSet::MwmId> mwmIds = {{1, MwmSet::MwmId(std::make_shared<MwmInfo>())},
                                                       {2, MwmSet::MwmId(std::make_shared<MwmInfo>())}};
  auto const getMwmId = [&mwmIds](routing::NumMwmId id) { return mwmIds.at(id); };
  size_t loaded = 0;
  double base = 0.0;
  auto const load = [&](routing::Segment const & segment)
  {
    ++loaded;
    return base + segment.GetMwmId() * 100.0 + segment.GetFeatureId();
  };
  auto const takeLoaded = [&loaded] { return std::exchange(loaded, 0); };
  using Altitudes = std::vector<double>;

  ev::RouteAltitudesCache cache;
  auto const route = MakeSegments({{1, 1}, {1, 2}, {2, 1}, {1, 1}});
  Altitudes const expected = {101.0, 102.0, 201.0, 101.0};
  TEST_EQUAL(cache.Get(route, getMwmId, load), expected, ());
  TEST_EQUAL(takeLoaded(), 3, ("one segment is there twice"));

  // The slider was moved.
  TEST_EQUAL(cache.Get(route, getMwmId, load), expected, ());
  TEST_EQUAL(takeLoaded(), 0, ());

  // The route with a charging stop: only the way to it is new.
  auto const withStop = MakeSegments({{1, 1}, {1, 7}, {1, 8}, {1, 2}, {2, 1}});
  TEST_EQUAL(cache.Get(withStop, getMwmId, load), Altitudes({101.0, 107.0, 108.0, 102.0, 201.0}), ());
  TEST_EQUAL(takeLoaded(), 2, ());

  // One of the maps was updated.
  mwmIds[1] = MwmSet::MwmId(std::make_shared<MwmInfo>());
  base = 1000.0;
  TEST_EQUAL(cache.Get(withStop, getMwmId, load), Altitudes({1101.0, 1107.0, 1108.0, 1102.0, 201.0}), ());
  TEST_EQUAL(takeLoaded(), 4, ());

  // Only the last route is kept.
  cache.Get(MakeSegments({{2, 5}}), getMwmId, load);
  TEST_EQUAL(takeLoaded(), 1, ());
  cache.Get(withStop, getMwmId, load);
  TEST_EQUAL(takeLoaded(), 5, ());
  TEST(cache.Get({}, getMwmId, load).empty(), ());
}

// Segments from the start or to the finish are not in any map.
UNIT_TEST(RouteAltitudesCache_FakeSegments)
{
  auto const getMwmId = [](routing::NumMwmId) -> MwmSet::MwmId
  {
    TEST(false, ("must not be called"));
    return {};
  };
  ev::RouteAltitudesCache cache;
  auto const altitudes = cache.Get(MakeSegments({{routing::kFakeNumMwmId, 0}}), getMwmId,
                                   [](routing::Segment const &) { return ev::kUnknownAltitude; });
  TEST_EQUAL(altitudes.size(), 1, ());
  TEST(!ev::IsKnownAltitude(altitudes[0]), ());
}

UNIT_TEST(MakeRoutePoints_AltitudesInOrder)
{
  auto const segments = MakeSegments({{1, 1}, {1, 2}, {1, 1}});
  auto const points = ev::MakeRoutePoints(segments, std::vector<double>{10.0, 20.0, 30.0});
  TEST_EQUAL(points.size(), 4, ());
  TEST_EQUAL(points[0].m_altitudeM, 10.0, ("start: same as the end of the first segment"));
  TEST_EQUAL(points[1].m_altitudeM, 10.0, ());
  TEST_EQUAL(points[2].m_altitudeM, 20.0, ());
  TEST_EQUAL(points[3].m_altitudeM, 30.0, ());
  TEST_EQUAL(points[3].m_distanceM, 300.0, ());
  TEST_EQUAL(points[3].m_timeSec, 30.0, ());
}
}  // namespace route_points_tests
