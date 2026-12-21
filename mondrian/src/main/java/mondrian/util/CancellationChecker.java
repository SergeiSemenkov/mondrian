/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2016-2017 Hitachi Vantara and others
// All Rights Reserved.
*/
package mondrian.util;

import mondrian.olap.MondrianProperties;
import mondrian.server.Execution;

/**
 * Encapsulates cancel and timeouts checks
 *
 * @author Yury_Bakhmutski
 * @since Jan 18, 2016
 */
public class CancellationChecker {

  public static void checkCancelOrTimeout(
      int currentIteration, Execution execution)
  {
    checkCancelOrTimeout((long) currentIteration, execution);
  }

  public static void checkCancelOrTimeout(
      long currentIteration, Execution execution)
  {
    int checkCancelOrTimeoutInterval = MondrianProperties.instance()
        .CheckCancelOrTimeoutInterval.get();
    // The interval is tested before the lock: callers check once per
    // iteration (a sort comparison, a cell), and only every Nth one checks;
    // locking the execution for the others was 2-4 % of a sort-heavy query's
    // CPU (BI01 CareManagement, JFR 2026-12-21). Execution.checkCancelOrTimeout
    // is synchronized itself.
    if (execution != null
        && checkCancelOrTimeoutInterval > 0
        && currentIteration % checkCancelOrTimeoutInterval == 0)
    {
      synchronized (execution) {
        execution.checkCancelOrTimeout();
      }
    }
  }
}
// End CancellationChecker.java
