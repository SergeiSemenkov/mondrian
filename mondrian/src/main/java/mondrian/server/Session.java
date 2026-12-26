/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 *
 * Copyright (c) 2021-2025 Sergei Semenkov.  All rights reserved.
 */

package mondrian.server;

import java.util.*;

import mondrian.xmla.XmlaException;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import org.olap4j.OlapException;

import mondrian.rolap.*;
import mondrian.rolap.agg.SegmentCacheManager;
import mondrian.rolap.agg.SegmentCacheWorker;
import mondrian.olap.MondrianServer;
import org.olap4j.Scenario;

public class Session
{
    private static final Logger LOGGER = LogManager.getLogger(Session.class);

    // Concurrent, because the reaper below walks this map on the timer thread
    // while request threads are adding and removing sessions.
    final static Map<String, Session> sessions =
            new java.util.concurrent.ConcurrentHashMap<String, Session>();

    static java.util.Timer timer = new Timer(true);
    static java.util.TimerTask timerTask = new java.util.TimerTask() {
        public void run() {
            // An exception thrown out of run() kills the timer thread for the
            // life of the JVM -- silently, since Timer has nowhere to report it
            // -- and idle sessions are then never reaped again. Nothing in here
            // is worth that, so everything is caught and logged.
            try {
                sweep();
            } catch (Throwable t) {
                LOGGER.error("Session reaper failed; sessions may not be reaped", t);
            }
        }

        private void sweep() {
            final long timeoutSeconds =
                    mondrian.olap.MondrianProperties.instance().IdleOrphanSessionTimeout.get();
            final java.time.LocalDateTime now = java.time.LocalDateTime.now();
            List<String> toRemove = new ArrayList<String>();
            for(Map.Entry<String, Session> entry : sessions.entrySet()) {
                Session session = entry.getValue();
                java.time.LocalDateTime checkInTime = session.checkInTime;
                if(checkInTime == null) {
                    // Cannot happen now that the constructor sets it, but a
                    // null here used to kill the timer thread outright.
                    continue;
                }
                java.time.Duration duration =
                        java.time.Duration.between(checkInTime, now);
                if(duration.getSeconds() > timeoutSeconds) {
                    toRemove.add(entry.getKey());
                }
            }
            for(String sessionId : toRemove) {
                try {
                    closeInternal(sessionId);
                } catch (Throwable t) {
                    // One session that will not close must not strand the rest.
                    LOGGER.error(
                            "Could not close idle session \"" + sessionId + "\"", t);
                }
            }
        }
    };
    static
    {
        timer.scheduleAtFixedRate(timerTask, 0, 60*1000);
    }

    String sessionId;

    /** Server-assigned small integer, reported to clients as SESSION_SPID. */
    private final int spid;

    private final java.time.LocalDateTime startTime;

    /**
     * Caller and catalog of the most recent request on this session, recorded
     * by {@code XmlaHandler} because they are not known when the session is
     * created - {@code BeginSession} is handled before the request is
     * authenticated. Null until the session carries a request.
     */
    private volatile String userName;
    private volatile String currentDatabase;

    private static final java.util.concurrent.atomic.AtomicInteger NEXT_SPID =
        new java.util.concurrent.atomic.AtomicInteger(1);

    Session(String sessionId)
    {
        this.sessionId = sessionId;
        this.spid = NEXT_SPID.getAndIncrement();
        this.startTime = java.time.LocalDateTime.now();
        // Set here rather than after the map insert below: the reaper reads
        // this field as soon as the session is reachable, and used to find it
        // null in that window.
        this.checkInTime = java.time.LocalDateTime.now();
    }

    public String getSessionId() {
        return sessionId;
    }

    public int getSpid() {
        return spid;
    }

    public java.time.LocalDateTime getStartTime() {
        return startTime;
    }

    /** Time of the most recent request on this session; drives idle reaping. */
    public java.time.LocalDateTime getCheckInTime() {
        return checkInTime;
    }

    public String getUserName() {
        return userName;
    }

    public String getCurrentDatabase() {
        return currentDatabase;
    }

    /**
     * Records who is using this session and against which catalog, for
     * DISCOVER_SESSIONS. Called once per request; the last request wins, which
     * is what "current database" means.
     */
    public void noteRequest(String userName, String currentDatabase) {
        if (userName != null) {
            this.userName = userName;
        }
        if (currentDatabase != null) {
            this.currentDatabase = currentDatabase;
        }
    }

    /**
     * A snapshot of the live sessions.
     *
     * <p>A copy, not the live map: DISCOVER_SESSIONS walks this while request
     * threads open and close sessions and the reaper removes idle ones.
     */
    public static java.util.List<Session> getSessions() {
        return new java.util.ArrayList<Session>(sessions.values());
    }
    public static Session create(String sessionId) throws OlapException
    {
        // The map is concurrent and so rejects a null key outright; sessions
        // are identified by id, and one with no id is not a session.
        if(sessionId == null) {
            throw new mondrian.xmla.XmlaException(
                    "XMLAnalysisError",
                    "0xc10c000a",
                    "Session id must not be null.",
                    new OlapException("Session id must not be null.")
            );
        }

        Session session = new Session(sessionId);

        // putIfAbsent rather than containsKey-then-put: two requests naming the
        // same session id would otherwise both pass the check and one would
        // silently replace the other's session.
        if(sessions.putIfAbsent(sessionId, session) != null) {
            throw new mondrian.xmla.XmlaException(
                    "XMLAnalysisError",
                    "0xc10c000a",
                    "Session with id \"" + sessionId + "\" already exists.",
                    new OlapException("Session with id \"" + sessionId + "\" already exists.")
            );
        }

        mondrian.metrics.SessionMetrics.setSessionCount(sessions.size());

        return session;
    }

    public static Session getWithoutCheck(String sessionId)
    {
        // A connection made without a sessionId asks with null, and must get
        // null back. ConcurrentHashMap.get(null) throws where HashMap.get(null)
        // did not, so the guard is load-bearing, not defensive.
        if(sessionId == null) {
            return null;
        }
        return sessions.get(sessionId);
    }

    public static Session get(String sessionId) throws OlapException
    {
        // One lookup, not containsKey-then-get: the reaper can remove the
        // session between the two, and this method must not return null.
        Session session = getWithoutCheck(sessionId);
        if(session == null) {
            throw new mondrian.xmla.XmlaException(
                    "XMLAnalysisError",
                    "0xc10c000a",
                    "Session with id \"" + sessionId + "\" does not exists.",
                    new SessionNotFoundException("Session with id \"" + sessionId + "\" does not exist")
            );
        }
        return session;
    }

    // Written by request threads, read by the timer thread.
    volatile java.time.LocalDateTime checkInTime = null;

    public static void checkIn(String sessionId) throws OlapException
    {
        Session session = get(sessionId);
        session.checkInTime = java.time.LocalDateTime.now();
    }

    static void closeInternal(String sessionId)
    {
        if(sessionId == null) {
            return;
        }

        List<RolapSchema> rolapSchemas = RolapSchemaPool.instance().getRolapSchemas();
        for(RolapSchema rolapSchema: rolapSchemas) {
            final String rolapSchemaSessionId = rolapSchema.getInternalConnection().getConnectInfo().get("sessionId");
            if(sessionId.equals(rolapSchemaSessionId)) {
                RolapSchemaPool.instance().remove(rolapSchema);
            }
        }

        Session session = sessions.get(sessionId);
        shutdownCacheManager(session);

        for(MondrianServerImpl mondrianServerImpl: mondrian.server.MondrianServerImpl.getServers()) {
            for(Statement statement: mondrianServerImpl.getStatements(sessionId)) {
                // cancel() before removeStatement(): removeStatement only drops the
                // bookkeeping entry, it does not stop a query. Without an explicit
                // cancel, a query still executing on another thread for this session
                // would keep running to completion -- against the DB, against cache --
                // orphaned from any session once the map entry is gone.
                try {
                    statement.cancel();
                } catch (Throwable t) {
                    // One statement that will not cancel must not strand the rest.
                    LOGGER.error(
                            "Could not cancel statement " + statement.getId()
                                    + " for closing session \"" + sessionId + "\"", t);
                }
                mondrianServerImpl.removeStatement(statement);
            }
        }

        sessions.remove(sessionId);
        // After the removal: from here on the registry makes no new entry for the session.
        for(MondrianServerImpl server: mondrian.server.MondrianServerImpl.getServers()) {
            try {
                server.getAggregationManager().getCacheMgr(null)
                        .getIndexRegistry().closeSession(sessionId);
            } catch (Throwable t) {
                // A server already shut down refuses, and has nothing left to let go of.
                LOGGER.debug("Segment indexes of session \"" + sessionId + "\" not released", t);
            }
        }
        mondrian.metrics.SessionMetrics.setSessionCount(sessions.size());
    }

    static void shutdownCacheManager(Session session) {
        if (session == null) {
            return;
        }
        final SegmentCacheManager manager;
        synchronized (session) {
            manager = session.segmentCacheManager;
            // Only once: every server that is shut down goes over all sessions, and a manager
            // refuses a second shutdown. The field stays: without it a query still running
            // would create a new manager, which nothing would ever shut down.
            if (manager == null || session.segmentCacheManagerShutDown) {
                return;
            }
            session.segmentCacheManagerShutDown = true;
        }
        // Send a shutdown command and wait for it to return.
        manager.shutdown();
        // Now we can cleanup.
        for (SegmentCacheWorker worker : manager.segmentCacheWorkers) {
            worker.shutdown();
        }
    }

    public static void shutdown()
    {
        for(Map.Entry<String, Session> entry : sessions.entrySet()) {
            shutdownCacheManager(entry.getValue());
        }
    }

    public static void close(String sessionId) throws OlapException
    {
        Session session = Session.get(sessionId);

        closeInternal(sessionId);
    }

    private volatile SegmentCacheManager segmentCacheManager = null;
    private boolean segmentCacheManagerShutDown = false; // under the session's lock

    /**
     * The session's segment cache manager, created on first use. Engine .129: created under the
     * session's lock. Power BI sends a new session's first visuals at once; unlocked, two of them
     * could each create a manager, and the one that lost kept its actor thread and thread pools
     * running for ever while its segments were invisible to the other's queries.
     */
    /** The session's segment cache manager, or null if none was created yet. */
    public SegmentCacheManager getSegmentCacheManager() {
        return this.segmentCacheManager;
    }

    public SegmentCacheManager getOrCreateSegmentCacheManager(MondrianServer server){
        SegmentCacheManager manager = this.segmentCacheManager;
        if (manager == null) {
            synchronized (this) {
                manager = this.segmentCacheManager;
                if (manager == null) {
                    manager = new SegmentCacheManager(server);
                    this.segmentCacheManager = manager;
                }
            }
        }
        return manager;
    }

    /**
     * Catalogs with a shared session of which this session has a copy of its own, because it
     * created a member or a set there (engine .133): those live in the schema copy, and in the
     * common one every other user would see them.
     */
    private final java.util.Set<String> ownCopies =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    public void useOwnCopy(String catalogName) {
        ownCopies.add(catalogName);
    }

    public boolean usesOwnCopy(String catalogName) {
        return catalogName != null && ownCopies.contains(catalogName);
    }

    private Scenario scenario = null;

    public void setScenario(Scenario scenario) {
        this.scenario = scenario;
    }

    /**
     * The MDX Compatibility the client last sent on this session
     * (DbpropMsmdMDXCompatibility), null if it never did. Remembered because a
     * client may send its connection properties on Discover only.
     */
    private volatile String mdxCompatibility;

    public String getMdxCompatibility() {
        return mdxCompatibility;
    }

    public void setMdxCompatibility(String mdxCompatibility) {
        this.mdxCompatibility = mdxCompatibility;
    }

    public Scenario getScenario() {
        return this.scenario;
    }

    public static class SessionNotFoundException extends Exception {
        public SessionNotFoundException(String faultString)
        {
            super(faultString);
        }
    }
}
