// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

import java.util.List;
import java.util.Objects;

/** What a {@link LicenseCheck} found: whether Kettle may start, why not, and what to tell the user. */
public final class LicenseResult {

  /** Whether Kettle may start. */
  public enum Status {
    /** It may start. */
    ALLOWED,
    /** It may not start until the licence is activated (Spoon offers activation when an implementation brings one). */
    NEEDS_ACTIVATION,
    /** It may not start. */
    REFUSED
  }

  /** A message for the log, and for Spoon's user when it is a warning or an error. */
  public record Notice( Level level, String text ) {
    /** How important a notice is. */
    public enum Level { INFO, WARNING, ERROR }

    public Notice {
      Objects.requireNonNull( level, "level" );
      Objects.requireNonNull( text, "text" );
    }
  }

  private static final LicenseResult ALLOWED_RESULT = new LicenseResult( Status.ALLOWED, null, List.of() );

  private final Status status;
  private final String reason;
  private final List<Notice> notices;

  private LicenseResult( Status status, String reason, List<Notice> notices ) {
    this.status = Objects.requireNonNull( status, "status" );
    this.reason = reason;
    this.notices = List.copyOf( notices );
  }

  /** Kettle may start, with nothing to say. */
  public static LicenseResult allowed() {
    return ALLOWED_RESULT;
  }

  /** Kettle may start; the notices go to the log (and warnings and errors to Spoon's user). */
  public static LicenseResult allowed( List<Notice> notices ) {
    return new LicenseResult( Status.ALLOWED, null, notices );
  }

  /** Kettle may not start until the licence is activated. */
  public static LicenseResult needsActivation( String reason ) {
    return new LicenseResult( Status.NEEDS_ACTIVATION, Objects.requireNonNull( reason, "reason" ), List.of() );
  }

  /** Kettle may not start. */
  public static LicenseResult refused( String reason ) {
    return new LicenseResult( Status.REFUSED, Objects.requireNonNull( reason, "reason" ), List.of() );
  }

  public Status status() {
    return status;
  }

  public boolean allowsStart() {
    return status == Status.ALLOWED;
  }

  /** Why Kettle may not start; null when it may. */
  public String reason() {
    return reason;
  }

  public List<Notice> notices() {
    return notices;
  }
}
