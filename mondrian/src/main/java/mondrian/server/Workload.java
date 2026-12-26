/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.server;

import mondrian.spi.WorkloadListener;
import mondrian.spi.WorkloadRecord;
import mondrian.xmla.MondrianModuleServletRegistrar;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Iterator;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The workload listener of this server, if a module provides one (engine .125; see
 * {@link WorkloadListener}). Looked up with {@link ServiceLoader} in the {@code /modules} class
 * loader, and looked up again when that loader changes (the modules folder was read again).
 * Without a listener nothing is built: {@link #active()} returns null and the engine's hooks
 * return at once.
 */
public final class Workload {
  private static final Logger LOGGER = LogManager.getLogger( Workload.class );

  /** Set by tests; wins over the module's listener. */
  private static volatile WorkloadListener override;

  private static volatile ClassLoader resolvedFor;
  private static volatile WorkloadListener resolved;
  private static final AtomicBoolean FAILURE_LOGGED = new AtomicBoolean();

  private Workload() {
  }

  /** The listener when there is one and it wants records now; otherwise null. Never throws. */
  public static WorkloadListener active() {
    try {
      WorkloadListener l = override != null ? override : moduleListener();
      return l != null && l.isEnabled() ? l : null;
    } catch ( Throwable t ) {
      logOnce( t );
      return null;
    }
  }

  /** As {@link #active()}, when that listener wants queries too (engine .143). */
  public static WorkloadListener activeForQueries() {
    final WorkloadListener l = active();
    try {
      return l != null && l.wantsQueries() ? l : null;
    } catch ( Throwable t ) {
      logOnce( t );
      return null;
    }
  }

  static void emit( WorkloadListener listener, mondrian.spi.QueryRecord record ) {
    try {
      listener.queryFinished( record );
    } catch ( Throwable t ) {
      logOnce( t );
    }
  }

  /** Passes a record to the listener; what the listener throws is logged once and dropped. */
  public static void emit( WorkloadListener listener, WorkloadRecord record ) {
    try {
      listener.statementFinished( record );
    } catch ( Throwable t ) {
      logOnce( t );
    }
  }

  /** For tests: a listener used instead of the module's; null to go back to the module's. */
  public static void setListener( WorkloadListener listener ) {
    override = listener;
  }

  private static WorkloadListener moduleListener() {
    ClassLoader loader = MondrianModuleServletRegistrar.modulesLoader;
    if ( loader == null ) {
      return null;
    }
    if ( loader != resolvedFor ) {
      synchronized ( Workload.class ) {
        if ( loader != resolvedFor ) {
          resolved = find( loader );
          resolvedFor = loader;
          if ( resolved != null ) {
            LOGGER.info( "Workload listener: " + resolved.getClass().getName() );
          }
        }
      }
    }
    return resolved;
  }

  private static WorkloadListener find( ClassLoader loader ) {
    try {
      Iterator<WorkloadListener> it = ServiceLoader.load( WorkloadListener.class, loader ).iterator();
      return it.hasNext() ? it.next() : null;
    } catch ( ServiceConfigurationError e ) {
      logOnce( e );
      return null;
    }
  }

  private static void logOnce( Throwable t ) {
    if ( FAILURE_LOGGED.compareAndSet( false, true ) ) {
      LOGGER.warn( "Workload listener failed; records are dropped (reported once)", t );
    }
  }
}

// End Workload.java
