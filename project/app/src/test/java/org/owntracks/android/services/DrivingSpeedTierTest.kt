package org.owntracks.android.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrivingSpeedTierTest {
  // Starting from the default interval, the band reflects the raw speed (no current band to stick).
  @Test
  fun `interval steps up as speed increases from default`() {
    val d = DrivingSpeedTier.DEFAULT_INTERVAL_SECONDS
    assertEquals(6, DrivingSpeedTier.intervalSecondsForSpeed(10f, d)) // city
    assertEquals(9, DrivingSpeedTier.intervalSecondsForSpeed(50f, d)) // arterial
    assertEquals(12, DrivingSpeedTier.intervalSecondsForSpeed(90f, d)) // highway
    assertEquals(16, DrivingSpeedTier.intervalSecondsForSpeed(130f, d)) // motorway
  }

  @Test
  fun `band is sticky within the hysteresis margin around a boundary`() {
    // Currently in the city band (6s); 32 km/h is just past the 30 boundary but within the 8
    // margin,
    // so we stay in the city band rather than flapping.
    assertEquals(6, DrivingSpeedTier.intervalSecondsForSpeed(32f, 6))
    // Clear the boundary by the margin (>= 38) to move up to the arterial band.
    assertEquals(9, DrivingSpeedTier.intervalSecondsForSpeed(38f, 6))
  }

  @Test
  fun `dropping speed only steps down past the lower boundary minus margin`() {
    // In the arterial band (9s); 25 km/h is below 30 but not below 30-8=22, so stay put.
    assertEquals(9, DrivingSpeedTier.intervalSecondsForSpeed(25f, 9))
    // Below 22 drops back to the city band.
    assertEquals(6, DrivingSpeedTier.intervalSecondsForSpeed(20f, 9))
  }

  @Test
  fun `large speed jumps cross multiple bands at once`() {
    assertEquals(16, DrivingSpeedTier.intervalSecondsForSpeed(130f, 6))
    assertEquals(6, DrivingSpeedTier.intervalSecondsForSpeed(0f, 16))
  }

  @Test
  fun `mps converts to kmh`() {
    assertEquals(36f, DrivingSpeedTier.mpsToKmh(10f), 0.001f)
  }

  // 2026-12-28 23:12:30 -> 23:13:24: 553 m in 54 s at 7 m / 10 m accuracy; both fixes reported
  // under 36 km/h, but the average (less both accuracies) is about 36 km/h.
  @Test
  fun `average speed between slow-reading drive fixes clears the threshold`() {
    val kmh = DrivingSpeedTier.derivedSpeedKmh(553f, 10f, 7f, 54.0)!!
    assertEquals(35.7f, kmh, 0.1f)
    assertTrue(kmh >= DrivingSpeedTier.DERIVED_SPEED_ENTER_KMH)
  }

  @Test
  fun `average speed discounts both fixes' accuracy`() {
    // A 100 m jump between two 50 m-accuracy (wifi) positions proves no movement at all.
    assertEquals(0f, DrivingSpeedTier.derivedSpeedKmh(100f, 50f, 50f, 60.0)!!, 0f)
  }

  @Test
  fun `running pace stays under the average-speed threshold`() {
    // 15 km/h for a minute is 250 m.
    val kmh = DrivingSpeedTier.derivedSpeedKmh(250f, 5f, 5f, 60.0)!!
    assertTrue(kmh < DrivingSpeedTier.DERIVED_SPEED_ENTER_KMH)
  }

  @Test
  fun `average speed is not trusted across too short or too long a gap`() {
    assertNull(DrivingSpeedTier.derivedSpeedKmh(200f, 5f, 5f, 5.0))
    // e.g. the first fix of a drive, hours after the last one at home
    assertNull(DrivingSpeedTier.derivedSpeedKmh(502f, 7f, 11f, 64_010.0))
  }
}
