#include "testing/testing.hpp"

#include "map/framework.hpp"
#include "map/routing_manager.hpp"
#include "map/routing_mark.hpp"

#include "platform/platform.hpp"

#include "geometry/mercator.hpp"

#include <chrono>
#include <memory>
#include <string>
#include <thread>
#include <utility>

namespace routing_manager_tests
{
using namespace std;

m2::PointD const kHome = mercator::FromLatLon(50.9430, 6.9583);
m2::PointD const kOffice = mercator::FromLatLon(50.9500, 6.9700);

RouteMarkData MakePoint(RouteMarkType type, m2::PointD const & position, bool isMyPosition)
{
  RouteMarkData data;
  data.m_pointType = type;
  data.m_position = position;
  data.m_isMyPosition = isMyPosition;
  return data;
}

/// A route from my position, saved by an app that the system stopped, and loaded by the next one.
class RestoredRoute
{
public:
  RestoredRoute()
  {
    {
      Framework before(FrameworkParams(false /* enableDiffs */));
      before.GetBookmarkManager().MyPositionMark().SetUserPosition(kHome, true /* hasPosition */);
      auto & manager = before.GetRoutingManager();
      manager.AddRoutePoint(MakePoint(RouteMarkType::Start, kHome, true /* isMyPosition */));
      manager.AddRoutePoint(MakePoint(RouteMarkType::Finish, kOffice, false /* isMyPosition */));
      manager.SaveRoutePoints();
      WaitFileThread();
    }

    m_framework = make_unique<Framework>(FrameworkParams(false /* enableDiffs */));
    Manager().SetRouteRecommendationListener([this](RoutingManager::Recommendation) { ++m_recommendations; });
    bool success = false;
    Manager().LoadRoutePoints([&success](bool result)
    {
      success = result;
      testing::StopEventLoop();
    });
    testing::RunEventLoop();
    TEST(success, ());
  }

  RoutingManager & Manager() { return m_framework->GetRoutingManager(); }

  void SetLocation()
  {
    m_framework->GetBookmarkManager().MyPositionMark().SetUserPosition(kHome, true /* hasPosition */);
    Manager().SetUserCurrentPosition(kHome);
  }

  int m_recommendations = 0;

private:
  static void WaitFileThread()
  {
    GetPlatform().RunTask(Platform::Thread::File, [] { testing::StopEventLoop(); });
    testing::RunEventLoop();
  }

  unique_ptr<Framework> m_framework;
};

UNIT_TEST(RoutingManager_RestoredStartIsMyPositionWithTheFirstLocation)
{
  RestoredRoute route;
  auto const points = route.Manager().GetRoutePoints();
  TEST_EQUAL(points.size(), 2, ());
  // Until there is a location, the last known one.
  TEST(!points[0].m_isMyPosition, ());
  TEST(points[0].m_position.EqualDxDy(kHome, 1e-6), ());
  TEST_EQUAL(route.m_recommendations, 0, ());

  // The first location takes longer than a moment, e.g. GPS after a cold start.
  this_thread::sleep_for(chrono::milliseconds(2500));
  route.SetLocation();
  TEST_EQUAL(route.m_recommendations, 1, ());
  route.SetLocation();
  TEST_EQUAL(route.m_recommendations, 1, ());
}

UNIT_TEST(RoutingManager_RestoredStartSetAgainAtTheSamePlaceWaits)
{
  RestoredRoute route;
  // The route planner sets the loaded points again.
  route.Manager().AddRoutePoint(MakePoint(RouteMarkType::Start, kHome, false /* isMyPosition */));
  route.Manager().AddRoutePoint(MakePoint(RouteMarkType::Finish, kOffice, false /* isMyPosition */));
  route.SetLocation();
  TEST_EQUAL(route.m_recommendations, 1, ());
}

UNIT_TEST(RoutingManager_RestoredStartChangedByTheUserStays)
{
  RestoredRoute route;
  route.Manager().AddRoutePoint(MakePoint(RouteMarkType::Start, kOffice, false /* isMyPosition */));
  route.SetLocation();
  TEST_EQUAL(route.m_recommendations, 0, ());
}
}  // namespace routing_manager_tests
