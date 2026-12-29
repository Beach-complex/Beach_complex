package com.beachcheck.lab;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/** A complete snapshot, not a delta. Revision is scoped to one beach and Korean calendar day. */
record ReservationCount(UUID beachId, LocalDate visitDate, int revision, int confirmed) {
  ReservationCount {
    Objects.requireNonNull(beachId);
    Objects.requireNonNull(visitDate);
    if (revision < 1 || confirmed < 0) {
      throw new IllegalArgumentException("Invalid reservation count snapshot");
    }
  }

  String key() {
    return key(beachId, visitDate);
  }

  static String key(UUID beachId, LocalDate date) {
    return "beach:reservations:v1:" + beachId + ":" + date;
  }
}
