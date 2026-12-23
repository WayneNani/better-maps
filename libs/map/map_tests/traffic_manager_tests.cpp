#include "testing/testing.hpp"

#include "map/framework.hpp"
#include "map/traffic_manager.hpp"

#include "traffxml/traff_source.hpp"

#include <vector>

namespace traffic_manager_tests
{
std::vector<traffxml::TraffSource *> GetSources(TrafficManager & manager)
{
  std::vector<traffxml::TraffSource *> sources;
  manager.RemoveTraffSourceIf([&sources](traffxml::TraffSource * source)
  {
    sources.push_back(source);
    return false;
  });
  return sources;
}

UNIT_TEST(Framework_SetTrafficHttpServer)
{
  Framework framework(FrameworkParams(false /* m_enableDiffs */));
  auto & manager = framework.GetTrafficManager();
  bool const oldEnabled = framework.LoadTrafficHttpEnabled();
  auto const oldUrl = framework.LoadTrafficHttpUrl();

  framework.SetTrafficHttpServer(false, "https://a.invalid/", "token-a");
  TEST(!framework.LoadTrafficHttpEnabled(), ());
  TEST_EQUAL(framework.LoadTrafficHttpUrl(), "https://a.invalid/", ());
  TEST(GetSources(manager).empty(), ());

  framework.SetTrafficHttpServer(true, "https://a.invalid/", "token-a");
  TEST(framework.LoadTrafficHttpEnabled(), ());
  auto const sources = GetSources(manager);
  TEST_EQUAL(sources.size(), 1, ());

  // Nothing changed: keep the source and its subscription.
  framework.SetTrafficHttpServer(true, "https://a.invalid/", "token-a");
  TEST_EQUAL(GetSources(manager), sources, ());

  framework.SetTrafficHttpServer(true, "https://b.invalid/", "token-b");
  TEST_EQUAL(framework.LoadTrafficHttpUrl(), "https://b.invalid/", ());
  TEST_EQUAL(GetSources(manager).size(), 1, ());

  framework.SetTrafficHttpServer(false, "https://b.invalid/", "");
  TEST(GetSources(manager).empty(), ());

  framework.SetTrafficHttpServer(oldEnabled, oldUrl, "");
}
}  // namespace traffic_manager_tests
