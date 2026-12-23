#include "traffic/coloring_view.hpp"

#include <limits>

namespace traffic
{
ColoringView::ColoringView(TrafficInfo::Coloring const & coloring, IsoTime const & now)
  : m_unconditional(&coloring.m_unconditional)
{
  double constexpr kInfinity = std::numeric_limits<double>::infinity();
  m_conditional.reserve(coloring.m_conditional.size());
  for (auto const & [condition, conditional] : coloring.m_conditional)
    m_conditional.push_back({condition.m_startTime ? condition.m_startTime->GetSecondsSince(now) : -kInfinity,
                             condition.m_endTime ? condition.m_endTime->GetSecondsSince(now) : kInfinity,
                             &conditional});
}

SpeedGroup ColoringView::GetUnconditional(TrafficInfo::RoadSegmentId const & segment) const
{
  auto const it = m_unconditional->find(segment);
  return it == m_unconditional->cend() ? SpeedGroup::Unknown : it->second;
}

SpeedGroup ColoringView::GetSpeedGroup(TrafficInfo::RoadSegmentId const & segment, double fromSec, double toSec) const
{
  auto result = GetUnconditional(segment);
  for (auto const & conditional : m_conditional)
  {
    if (toSec < conditional.m_startSec || fromSec > conditional.m_endSec)
      continue;
    auto const it = conditional.m_coloring->find(segment);
    if (it != conditional.m_coloring->cend())
      result = MergeSpeedGroups(result, it->second);
  }
  return result;
}
}  // namespace traffic
