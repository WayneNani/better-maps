#pragma once

#include "traffic/iso_time.hpp"
#include "traffic/speed_groups.hpp"
#include "traffic/traffic_info.hpp"

#include <vector>

namespace traffic
{
/**
 * @brief Looks up the speed groups of many segments in the coloring of one MWM.
 *
 * Whether conditions are true is evaluated relative to a fixed point in time, i.e. the clock is not read for every
 * segment, and all lookups are consistent.
 *
 * The coloring must outlive this instance and must not be changed.
 */
class ColoringView
{
public:
  ColoringView(TrafficInfo::Coloring const & coloring, IsoTime const & now);

  /** Returns the unconditional speed group of a segment, or `SpeedGroup::Unknown`. */
  SpeedGroup GetUnconditional(TrafficInfo::RoadSegmentId const & segment) const;

  /**
   * @brief Returns the most restrictive speed group of a segment, or `SpeedGroup::Unknown`.
   *
   * @param segment The segment.
   * @param fromSec The beginning of the period to examine, in seconds from the point in time passed to the constructor.
   * @param toSec The end of the period. Conditional entries apply if their condition is true at any time from `fromSec`
   * to `toSec`, both inclusive.
   */
  SpeedGroup GetSpeedGroup(TrafficInfo::RoadSegmentId const & segment, double fromSec, double toSec) const;

private:
  struct Conditional
  {
    double m_startSec;
    double m_endSec;
    TrafficInfo::SimpleColoring const * m_coloring;
  };

  TrafficInfo::SimpleColoring const * m_unconditional;
  std::vector<Conditional> m_conditional;
};
}  // namespace traffic
