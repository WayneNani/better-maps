#include "testing/testing.hpp"

#include "traffic/coloring_view.hpp"

#include <cstdint>
#include <limits>
#include <optional>
#include <random>

namespace coloring_view_tests
{
using traffic::Condition;
using traffic::IsoTime;
using traffic::SpeedGroup;
using traffic::TrafficInfo;

TrafficInfo::RoadSegmentId MakeSegment(uint32_t fid)
{
  return {fid, 0, TrafficInfo::RoadSegmentId::kForwardDirection};
}

TrafficInfo::Coloring MakeColoring(size_t conditions, uint32_t segments)
{
  std::mt19937 rng(42);
  std::uniform_int_distribution<int> group(0, static_cast<int>(SpeedGroup::Count) - 1);
  std::uniform_int_distribution<int> offset(-10000, 10000);
  TrafficInfo::Coloring coloring;
  for (uint32_t i = 0; i < segments; i += 2)
    coloring.m_unconditional[MakeSegment(i)] = static_cast<SpeedGroup>(group(rng));
  for (size_t c = 0; c < conditions; ++c)
  {
    int const start = offset(rng);
    Condition condition(c % 5 == 0 ? std::nullopt : std::optional(IsoTime::SecondsFromNow(start)),
                        c % 5 == 1 ? std::nullopt : std::optional(IsoTime::SecondsFromNow(start + 5000)));
    auto & conditional = coloring.m_conditional[condition];
    for (uint32_t i = c % 3; i < segments; i += 3)
      conditional[MakeSegment(i)] = static_cast<SpeedGroup>(group(rng));
  }
  return coloring;
}

/// The straightforward way, which reads the clock for every segment.
SpeedGroup GetExpected(TrafficInfo::Coloring const & coloring, TrafficInfo::RoadSegmentId const & segment,
                       double fromSec, double toSec)
{
  auto result = SpeedGroup::Unknown;
  if (auto const it = coloring.m_unconditional.find(segment); it != coloring.m_unconditional.cend())
    result = it->second;
  auto const from = IsoTime::SecondsFromNow(fromSec);
  auto const to = IsoTime::SecondsFromNow(toSec);
  for (auto const & [condition, conditional] : coloring.m_conditional)
    if (condition.IsTrueDuring(from, to))
      if (auto const it = conditional.find(segment); it != conditional.cend())
        result = traffic::MergeSpeedGroups(result, it->second);
  return result;
}

UNIT_TEST(ColoringView_SameAsConditions)
{
  uint32_t constexpr kSegments = 100;
  auto const coloring = MakeColoring(40 /* conditions */, kSegments);
  traffic::ColoringView const view(coloring, IsoTime::Now());
  size_t conditional = 0;
  // The bounds of the conditions are whole seconds: stay away from them, as the test takes some time.
  for (double from = -20000.5; from < 20000; from += 1999)
    for (double const length : {0.0, 7200.0})
      for (uint32_t i = 0; i < kSegments; ++i)
      {
        auto const segment = MakeSegment(i);
        auto const actual = view.GetSpeedGroup(segment, from, from + length);
        TEST_EQUAL(actual, GetExpected(coloring, segment, from, from + length), (i, from, length));
        conditional += actual != view.GetUnconditional(segment);
      }
  TEST_GREATER(conditional, 1000, ());
}

UNIT_TEST(ColoringView_Bounds)
{
  auto const now = IsoTime::Now();
  auto const start = *IsoTime::ParseIsoTime("2026-12-01T12:00:00Z");
  auto const end = *IsoTime::ParseIsoTime("2026-12-01T13:00:00Z");
  TEST_EQUAL(end.GetSecondsSince(start), 3600.0, ());
  TEST_EQUAL(start.GetSecondsSince(end), -3600.0, ());

  TrafficInfo::Coloring coloring;
  coloring.m_conditional[Condition(start, end)][MakeSegment(1)] = SpeedGroup::G1;
  coloring.m_conditional[Condition({}, {})][MakeSegment(2)] = SpeedGroup::G2;
  traffic::ColoringView const view(coloring, start);
  TEST_EQUAL(view.GetUnconditional(MakeSegment(1)), SpeedGroup::Unknown, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), 0, 0), SpeedGroup::G1, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), 3600, 3600), SpeedGroup::G1, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), -10, -1), SpeedGroup::Unknown, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), 3601, 5000), SpeedGroup::Unknown, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), -10, 5000), SpeedGroup::G1, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(3), 0, 0), SpeedGroup::Unknown, ());

  // An unreachable segment has an infinite weight.
  double const infinity = std::numeric_limits<double>::infinity();
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(1), infinity, infinity), SpeedGroup::Unknown, ());
  TEST_EQUAL(view.GetSpeedGroup(MakeSegment(2), infinity, infinity), SpeedGroup::G2, ());

  traffic::ColoringView const past(coloring, now);
  TEST_EQUAL(past.GetSpeedGroup(MakeSegment(2), 0, 0), SpeedGroup::G2, ());
}
}  // namespace coloring_view_tests
