/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/

package mondrian.server;

import mondrian.olap.MondrianServer;
import mondrian.olap.Util;
import mondrian.spi.CatalogLocator;
import mondrian.spi.impl.IdentityCatalogLocator;
import mondrian.util.LockBox;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

/**
 * Registry of all servers within this JVM, and also serves as a factory for
 * servers.
 *
 * <p>This class is not a public API. User applications should use the
 * methods in {@link mondrian.olap.MondrianServer}.
 *
 * @author jhyde
 */
public class MondrianServerRegistry {
    public static final Logger logger =
        LogManager.getLogger(MondrianServerRegistry.class);
    public static final MondrianServerRegistry INSTANCE =
        new MondrianServerRegistry();

    public MondrianServerRegistry() {
        super();
    }

    /**
     * Registry of all servers.
     */
    final LockBox lockBox = new LockBox();

    /**
     * The server without a catalog list, for connections made where there is no
     * common server (programs that embed the engine, tests). Created when it is
     * first asked for, so that a web application has only its common one.
     */
    private MondrianServer staticServer;

    /** See {@link #createCommon}. */
    private volatile MondrianServer commonServer;

    private synchronized MondrianServer staticServer() {
        if (staticServer == null) {
            final CatalogLocator locator = new IdentityCatalogLocator();
            staticServer =
                new MondrianServerImpl(this, new ImplicitRepository(), locator);
        }
        return staticServer;
    }

    synchronized boolean isStatic(MondrianServer server) {
        return server == staticServer;
    }

    /**
     * Creates the server that reads the catalog list and makes it the common one
     * (engine .143): connections that name no server, which is how MCP and REST
     * open theirs, and the schemas' internal connections use it too, so that XML/A,
     * MCP and REST have one cell cache. The first one created is the common one,
     * until it is shut down; a further one is only its creator's.
     */
    public synchronized MondrianServer createCommon(
        RepositoryContentFinder contentFinder,
        CatalogLocator catalogLocator)
    {
        final MondrianServer server =
            createWithRepository(contentFinder, catalogLocator);
        if (contentFinder == null) {
            return server;
        }
        if (commonServer == null) {
            if (staticServer != null) {
                logger.info(
                    "A server without a catalog list was already in use when the"
                    + " common server was created");
            }
            commonServer = server;
        } else {
            logger.warn(
                "There is a common server already (id=" + commonServer.getId()
                + "); the server with id=" + server.getId()
                + " has caches of its own");
        }
        return server;
    }

    /** Called when a server is shut down. */
    synchronized void onShutdown(MondrianServer server) {
        if (commonServer == server) {
            commonServer = null;
        }
    }

    /**
     * Looks up a server with a given id. If the id is null, returns the
     * static server.
     *
     * @param instanceId Unique identifier of server instance
     * @return Server
     * @throws RuntimeException if no server instance exists
     */
    public MondrianServer serverForId(String instanceId) {
        if (instanceId != null) {
            final LockBox.Entry entry = lockBox.get(instanceId);
            if (entry == null) {
                throw Util.newError(
                    "No server instance has id '" + instanceId + "'");
            }
            return (MondrianServer) entry.getValue();
        } else {
            final MondrianServer common = commonServer;
            return common != null ? common : staticServer();
        }
    }

    public String getCopyrightYear() {
        return MondrianServerVersion.COPYRIGHT_YEAR;
    }

    public String getProductVersion() {
        return MondrianServerVersion.VERSION;
    }

    public int getSchemaVersion() { return MondrianServerVersion.SCHEMA_VERSION; }

    public MondrianServer.MondrianVersion getVersion() {
        if (logger.isDebugEnabled()){
            logger.debug(" Vendor: " + MondrianServerVersion.VENDOR);
            final String title = MondrianServerVersion.NAME;
            logger.debug("  Title: " + title);
            final String versionString = MondrianServerVersion.VERSION;
            logger.debug("Version: " + versionString);
            final int majorVersion = MondrianServerVersion.MAJOR_VERSION;
            logger.debug(String.format("Major Version: %d", majorVersion));
            final int minorVersion = MondrianServerVersion.MINOR_VERSION;
            logger.debug(String.format("Minor Version: %d", minorVersion));
        }
        final StringBuilder sb = new StringBuilder();
        try {
            Integer.parseInt(MondrianServerVersion.VERSION);
            sb.append(MondrianServerVersion.VERSION);
        } catch (NumberFormatException e) {
            // Version is not a number (e.g. "TRUNK-SNAPSHOT").
            // Fall back on VersionMajor, VersionMinor, if present.
            final String versionMajor =
                String.valueOf(MondrianServerVersion.MAJOR_VERSION);
            final String versionMinor =
                String.valueOf(MondrianServerVersion.MINOR_VERSION);
            if (versionMajor != null) {
                sb.append(versionMajor);
            }
            if (versionMinor != null) {
                sb.append(".").append(versionMinor);
            }
        }
        return new MondrianServer.MondrianVersion() {
            public String getVersionString() {
                return sb.toString();
            }
            public String getProductName() {
                return MondrianServerVersion.NAME;
            }
            public int getMinorVersion() {
                return MondrianServerVersion.MINOR_VERSION;
            }
            public int getMajorVersion() {
                return MondrianServerVersion.MAJOR_VERSION;
            }
            public int getSchemaVersion() {
                return MondrianServerVersion.SCHEMA_VERSION;
            }
        };
    }

    public MondrianServer createWithRepository(
        RepositoryContentFinder contentFinder,
        CatalogLocator catalogLocator)
    {
        if (catalogLocator == null) {
            catalogLocator = new IdentityCatalogLocator();
        }
        final Repository repository;
        if (contentFinder == null) {
            return staticServer();
        }
        repository = new FileRepository(contentFinder, catalogLocator);
        return new MondrianServerImpl(this, repository, catalogLocator);
    }
}

// End MondrianServerRegistry.java
