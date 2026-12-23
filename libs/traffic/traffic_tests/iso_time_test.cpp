#include "testing/testing.hpp"

#include "traffic/iso_time.hpp"
#include "traffic/traffic_info.hpp"

#include <optional>
#include <string>

namespace iso_time_test
{
using traffic::Condition;
using traffic::IsoTime;

std::string Parse(std::string const & time)
{
  auto const result = IsoTime::ParseIsoTime(time);
  return result ? result->ToString() : "invalid";
}

UNIT_TEST(IsoTime_Parse)
{
  TEST_EQUAL(Parse("2019-11-01T11:45:42Z"), "2019-11-01T11:45:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42"), "2019-11-01T11:45:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42+01:00"), "2019-11-01T10:45:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42-0130"), "2019-11-01T13:15:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42+01"), "2019-11-01T10:45:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42.645Z"), "2019-11-01T11:45:43Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42.4Z"), "2019-11-01T11:45:42Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42."), "2019-11-01T11:45:42Z", ());

  for (std::string const invalid : {"", "2019-11-01", "11:45:42", "today"})
    TEST_EQUAL(Parse(invalid), "invalid", (invalid));
}

// Seconds with very many digits are not representable as a float; std::stof() throws for these.
UNIT_TEST(IsoTime_ParseManyFractionalDigits)
{
  TEST_EQUAL(Parse("2019-11-01T11:45:00." + std::string(100, '0') + "1Z"), "2019-11-01T11:45:00Z", ());
  TEST_EQUAL(Parse("2019-11-01T11:45:42.6" + std::string(100, '1') + "Z"), "2019-11-01T11:45:43Z", ());
}

// "Until further notice" is sometimes sent as the year 9999. The system clock counts nanoseconds in 64 bits on some
// platforms, i.e. it ends in 2262; such a time must not wrap around into the past.
UNIT_TEST(IsoTime_ParseFarFuture)
{
  auto const farFuture = IsoTime::ParseIsoTime("9999-12-31T23:59:59Z");
  TEST(farFuture, ());
  TEST(!IsoTime(*farFuture).IsPast(), ());
  TEST(*farFuture > *IsoTime::ParseIsoTime("2200-01-01T00:00:00Z"), ());

  auto const farPast = IsoTime::ParseIsoTime("0000-01-01T00:00:00Z");
  TEST(farPast, ());
  TEST(*farPast < *IsoTime::ParseIsoTime("1900-01-01T00:00:00Z"), ());
}

// A missing start or end time leaves that side of the period open, see Condition.
UNIT_TEST(Condition_OpenPeriods)
{
  auto const time = [](std::string const & hour) { return *IsoTime::ParseIsoTime("2026-01-01T" + hour + ":00:00Z"); };

  Condition const from10(time("10"), std::nullopt);
  TEST(!from10.IsTrueAt(time("09")), ());
  TEST(from10.IsTrueAt(time("10")), ());
  TEST(from10.IsTrueAt(time("11")), ());
  TEST(!from10.IsTrueDuring(time("08"), time("09")), ());
  TEST(from10.IsTrueDuring(time("09"), time("11")), ());
  TEST(from10.IsTrueDuring(time("11"), time("12")), ());

  Condition const until10(std::nullopt, time("10"));
  TEST(until10.IsTrueAt(time("09")), ());
  TEST(!until10.IsTrueAt(time("11")), ());
  TEST(until10.IsTrueDuring(time("09"), time("11")), ());
  TEST(!until10.IsTrueDuring(time("11"), time("12")), ());

  Condition const between(time("10"), time("12"));
  TEST(!between.IsTrueAt(time("09")), ());
  TEST(between.IsTrueAt(time("11")), ());
  TEST(!between.IsTrueAt(time("13")), ());

  Condition const always(std::nullopt, std::nullopt);
  TEST(always.IsTrueAt(time("09")), ());
  TEST(always.IsTrueDuring(time("08"), time("09")), ());
}
}  // namespace iso_time_test
