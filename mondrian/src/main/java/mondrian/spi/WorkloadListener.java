/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.spi;

/**
 * Receives one {@link WorkloadRecord} for each SQL statement the engine has sent to a database
 * (engine .125): what the statement asked for -- fact table, columns, measures, filters -- and
 * what it cost. Statements answered from the segment cache never reach the database and have no
 * record.
 *
 * <p>Found through {@link java.util.ServiceLoader} in the {@code /modules} class loader
 * ({@code META-INF/services/mondrian.spi.WorkloadListener}), by {@link mondrian.server.Workload}.
 * The {@code workload} module (emondrian-workload) is the implementation; without it the engine
 * builds no records at all.
 *
 * <p><b>Frozen.</b> The module is compiled against this interface and loaded at run time: renaming
 * it or changing a signature still compiles on both sides and leaves the server without a
 * listener, silently. Add a default method instead.
 *
 * <p>Called on the thread that ran the statement, after it closed. An implementation must return
 * quickly (queue the record, never write it on this thread) and must not throw; what it throws is
 * logged once and dropped.
 */
public interface WorkloadListener {

  /**
   * Whether records are wanted now. Checked before a record is built, so a listener that is
   * switched off costs the engine nothing but this call.
   */
  default boolean isEnabled() {
    return true;
  }

  /** One SQL statement, finished (or failed). */
  void statementFinished( WorkloadRecord record );

  /**
   * Whether {@link #queryFinished} is wanted too (engine .143). False by default: a listener from
   * before costs the engine nothing more.
   */
  default boolean wantsQueries() {
    return false;
  }

  /**
   * One query a client sent (engine .143), when its request is answered and its last SQL statement
   * has ended. Same rules as {@link #statementFinished}.
   */
  default void queryFinished( QueryRecord record ) {
  }
}

// End WorkloadListener.java
