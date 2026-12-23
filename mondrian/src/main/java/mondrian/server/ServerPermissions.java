/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Sergei Semenkov
// All Rights Reserved.
*/

package mondrian.server;

import mondrian.olap.MondrianDef;
import mondrian.olap.MondrianProperties;
import mondrian.rolap.RolapSchema;
import mondrian.xmla.DataSourcesConfig;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eigenbase.xom.DOMWrapper;
import org.eigenbase.xom.Parser;
import org.eigenbase.xom.XOMUtil;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Authorization for the server's <em>administrative</em> operations: editing
 * schema files, editing the catalog registry (datasources.xml), reading log
 * files and installing license files.
 *
 * <p>These are granted at two levels, because they have two different scopes:</p>
 *
 * <ul>
 * <li><b>Reading and writing one catalog's schema XML</b> is scoped to that
 * catalog, and is granted by the schema's own roles, with a
 * {@code schemaAccess} attribute on {@code <Role>}.</li>
 *
 * <li><b>Reading logs, editing datasources.xml and installing licenses</b> are
 * server-wide, and are configured in {@code mondrian.properties} (or as
 * {@code -Dmondrian.security.*} system properties, which
 * {@link mondrian.olap.MondrianPropertiesBase#populate} copies in), one
 * property per grant listing the roles that hold it --
 * {@code mondrian.security.<schema|database|logs|license|impersonate|dashboard|cache>.<value>}
 * -- plus {@code mondrian.security.defaultRole}. A role is a user name or a
 * group name of the caller; there is no separate membership list.</li>
 * </ul>
 *
 * <p>The split is not cosmetic. A schema file is itself editable through the
 * server -- by {@code Alter ObjectType=Schema} and by the MCP
 * {@code save_schema} tool -- so a server-wide right declared in one would be a
 * right its holder could grant themselves, and (before this split) could grant
 * to everyone by writing it onto the schema's {@code defaultRole}. Server-wide
 * rights therefore live only where no endpoint can write them.</p>
 *
 * <p>A user holds a capability if any role they hold is granted it.
 * Callers with no identity, and callers matching no role, are resolved against
 * the default role -- {@code mondrian.security.defaultRole} at server level, the
 * schema's {@code defaultRole} attribute at catalog level.</p>
 *
 * <p>An unconfigured capability is not enforced: a right with no grant
 * property is open, and with no role declaring {@code schemaAccess} either,
 * schema access is open. Each right is enforced from the moment its own
 * property appears. Impersonation alone is never open.</p>
 */
public class ServerPermissions {

    private static final Logger LOGGER =
        LogManager.getLogger(ServerPermissions.class);

    private ServerPermissions() {
    }

    /** An administrative operation that a role may be granted. */
    public enum Capability {
        SCHEMA_READ("schema", true, "read", "write"),
        SCHEMA_WRITE("schema", true, "write"),
        DATABASE_READ("database", false, "read", "manage"),
        DATABASE_MANAGE("database", false, "manage"),
        LOGS_READ("logs", false, "read"),
        LICENSE_MANAGE("license", false, "manage"),
        /**
         * Running a request as another user, named by the XML/A
         * {@code EffectiveUserName} property -- what the Power BI on-premises
         * gateway does for every viewer. Unlike the other server-wide
         * capabilities it is never granted by default: see
         * {@link #mayImpersonate}.
         */
        IMPERSONATE("impersonate", false, "allow"),
        /**
         * Administering every dashboard of the Dashboard application: reading,
         * changing and deleting any of them and giving rights on it. The
         * engine does not enforce it; the Dashboard reads this grant from the
         * same security file. It is listed here so that the file may carry it
         * (an unknown key denies every grant). Like {@link #IMPERSONATE} it is
         * never held unless listed: see {@link #mayManageDashboards}.
         */
        DASHBOARD_MANAGE("dashboard", false, "manage"),
        /**
         * Resetting the common session of a catalog declared
         * {@code sharedSession="true"} (engine .134), and nothing else: for
         * the account of the job that loads the data. Whoever holds
         * {@link #DATABASE_MANAGE} holds it too, and with no line of its own
         * {@code database.manage} alone decides: see
         * {@link #decideCacheReset}.
         */
        CACHE_RESET("cache", false, "reset");

        private final String attribute;
        private final boolean catalogScoped;
        private final String[] satisfyingValues;

        Capability(
            String attribute,
            boolean catalogScoped,
            String... satisfyingValues)
        {
            this.attribute = attribute;
            this.catalogScoped = catalogScoped;
            this.satisfyingValues = satisfyingValues;
        }

        /** The property/attribute name this capability is granted under. */
        public String getAttribute() {
            return attribute;
        }

        /**
         * The property that grants this capability, e.g.
         * {@code mondrian.security.schema.write}. A grant of a greater value
         * of the same attribute grants it too: {@code schema.write} grants
         * {@link #SCHEMA_READ}, {@code database.manage} grants
         * {@link #DATABASE_READ}.
         */
        public String getPropertyName() {
            return PROPERTY_PREFIX + attribute + "." + satisfyingValues[0];
        }

        /** The least value that satisfies this capability. */
        public String getRequiredValue() {
            return satisfyingValues[0];
        }

        /**
         * Whether this capability is scoped to a single catalog (and so can be
         * granted by a schema), rather than server-wide.
         */
        public boolean isCatalogScoped() {
            return catalogScoped;
        }

        /** Human-readable form used in error messages, e.g. {@code schema="write"}. */
        public String describe() {
            return attribute + "=\"" + satisfyingValues[0] + "\"";
        }

        /** Whether a granted value, as written in a schema or a property, suffices. */
        boolean satisfiedBy(String value) {
            if (value == null) {
                return false;
            }
            final String trimmed = value.trim();
            for (String satisfying : satisfyingValues) {
                if (satisfying.equalsIgnoreCase(trimmed)) {
                    return true;
                }
            }
            return false;
        }
    }

    // -----------------------------------------------------------------------
    // Identity
    // -----------------------------------------------------------------------

    /**
     * The caller, as far as role matching is concerned: a user name plus a way
     * to test membership of a named group. Membership is tested by name rather
     * than by enumerating groups so that the container's own realm can answer
     * it ({@link HttpServletRequest#isUserInRole}) without this class needing
     * to know how groups are stored.
     */
    public interface Identity {
        /** The authenticated user name, or null if the caller is anonymous. */
        String getUser();

        /**
         * Whether this caller is the user named {@code name}, or belongs to a
         * group of that name. Comparison is case-insensitive.
         */
        boolean isMember(String name);
    }

    /** An identity with no user name and no groups. Matches no role member. */
    public static final Identity ANONYMOUS = new Identity() {
        public String getUser() {
            return null;
        }

        public boolean isMember(String name) {
            return false;
        }
    };

    /**
     * Builds an identity from an explicit user name and group list, as XML/A
     * requests carry it (see
     * {@link mondrian.xmla.XmlaRequest#getAuthenticatedUser}).
     *
     * @param user Authenticated user name; may be null
     * @param groups Group names; may be null
     */
    public static Identity identity(String user, String[] groups) {
        final List<String> names = new ArrayList<String>();
        if (user != null && !user.trim().isEmpty()) {
            names.add(user.trim());
        }
        if (groups != null) {
            for (String group : groups) {
                if (group != null && !group.trim().isEmpty()) {
                    names.add(group.trim());
                }
            }
        }
        if (names.isEmpty()) {
            return ANONYMOUS;
        }
        final String userName = user;
        return new Identity() {
            public String getUser() {
                return userName;
            }

            public boolean isMember(String name) {
                for (String candidate : names) {
                    if (candidate.equalsIgnoreCase(name)) {
                        return true;
                    }
                }
                return false;
            }
        };
    }

    /**
     * System property that opts in to trusting the
     * {@code X-Forwarded-User}/{@code X-Forwarded-Groups} request headers.
     *
     * <p>Off by default, and deliberately so: those headers are only as
     * trustworthy as the proxy in front of this server, which must
     * <em>overwrite</em> rather than pass through any copy a client supplies.
     * Where nothing strips them, any client could set them and name itself any
     * user it likes, which would make every grant below meaningless. Set this
     * to {@code true} only once such a proxy is in place.</p>
     *
     * <p>This is the servlet-side equivalent of choosing to register
     * {@code ForwardedAuthenticationXmlaRequestCallback} for XML/A: both are
     * opt-in, so the two paths trust the same things.</p>
     */
    public static final String TRUST_FORWARDED_HEADERS_PROPERTY =
        "emondrian.security.trustForwardedUser";

    /**
     * Builds an identity from a plain servlet request, for the endpoints that
     * are not XML/A ({@code /logs}, the license module). The container's own
     * authentication is used; the {@code X-Forwarded-*} headers are consulted
     * only when {@link #TRUST_FORWARDED_HEADERS_PROPERTY} says a trusted proxy
     * sets them.
     */
    public static Identity identity(HttpServletRequest request) {
        if (request == null) {
            return ANONYMOUS;
        }
        final Principal principal = request.getUserPrincipal();
        if (principal != null) {
            final String userName = principal.getName();
            return new Identity() {
                public String getUser() {
                    return userName;
                }

                public boolean isMember(String name) {
                    return (userName != null && userName.equalsIgnoreCase(name))
                        || request.isUserInRole(name);
                }
            };
        }
        if (!trustsForwardedHeaders(request)) {
            return ANONYMOUS;
        }
        return identity(
            request.getHeader("X-Forwarded-User"),
            splitGroups(request.getHeader("X-Forwarded-Groups")));
    }

    /**
     * Environment variable holding the secret the authentication gateway
     * sends with every request it forwards ({@link #FORWARDED_SECRET_HEADER}).
     * The {@code X-Forwarded-*} identity headers are believed only on a
     * request that carries it, so a caller that reaches this server around the
     * gateway (from the host, or from another container on its network)
     * cannot name itself a user. An environment variable, not a system
     * property: {@code -D} options are visible in the process list and the JVM
     * prints {@code JAVA_TOOL_OPTIONS} at start.
     */
    public static final String FORWARDED_SECRET_ENV =
        "EMONDRIAN_FORWARDED_SECRET";

    /** The request header carrying the gateway's secret. */
    public static final String FORWARDED_SECRET_HEADER = "X-Forwarded-Secret";

    /** The headers that name a caller, believed only with the secret. */
    public static final String[] FORWARDED_IDENTITY_HEADERS = {
        "X-Forwarded-User", "X-Forwarded-Groups", "X-Forwarded-Client",
        "X-Forwarded-Access-Token"
    };

    /**
     * Request attribute {@link ForwardedHeadersFilter} sets on a request whose
     * secret it checked and found right; it then hides the header itself from
     * everything after it. A client cannot set a request attribute.
     */
    public static final String FORWARDED_TRUSTED_ATTRIBUTE =
        "mondrian.server.forwardedHeadersTrusted";

    /** Shorter secrets are refused, as if none were set. */
    static final int MIN_FORWARDED_SECRET_LENGTH = 32;

    /** SHA-256 of the secret, or null when there is none (or it is too short). */
    private static volatile byte[] forwardedSecretDigest =
        secretDigest(System.getenv(FORWARDED_SECRET_ENV));

    static byte[] secretDigest(String secret) {
        if (secret == null || secret.trim().length() < MIN_FORWARDED_SECRET_LENGTH) {
            return null;
        }
        return sha256(secret.trim());
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** For tests: the secret as if read from {@link #FORWARDED_SECRET_ENV}. */
    static void setForwardedSecret(String secret) {
        forwardedSecretDigest = secretDigest(secret);
    }

    /** Whether -Demondrian.security.trustForwardedUser=true is set. */
    public static boolean trustForwardedHeaders() {
        return Boolean.parseBoolean(
            System.getProperty(TRUST_FORWARDED_HEADERS_PROPERTY, "false"));
    }

    /** Whether a secret is configured, so that forwarded headers can be believed at all. */
    public static boolean forwardedSecretConfigured() {
        return forwardedSecretDigest != null;
    }

    /**
     * Whether this request's {@code X-Forwarded-*} identity headers may be
     * believed: trust is switched on, a secret is configured, and the request
     * carries it (checked by {@link ForwardedHeadersFilter}, or here in
     * constant time when that filter is not installed). Fails closed: with
     * trust on and no secret configured, nothing is believed.
     */
    public static boolean trustsForwardedHeaders(HttpServletRequest request) {
        if (request == null || !trustForwardedHeaders()) {
            return false;
        }
        final byte[] expected = forwardedSecretDigest;
        if (expected == null) {
            return false;
        }
        if (Boolean.TRUE.equals(request.getAttribute(FORWARDED_TRUSTED_ATTRIBUTE))) {
            return true;
        }
        return secretMatches(request.getHeader(FORWARDED_SECRET_HEADER));
    }

    /** Constant-time comparison of a presented secret with the configured one. */
    static boolean secretMatches(String presented) {
        final byte[] expected = forwardedSecretDigest;
        if (expected == null || presented == null) {
            return false;
        }
        return MessageDigest.isEqual(expected, sha256(presented.trim()));
    }

    /** Whether the request names a caller in any {@code X-Forwarded-*} identity header. */
    public static boolean carriesForwardedIdentity(HttpServletRequest request) {
        for (String name : FORWARDED_IDENTITY_HEADERS) {
            final String value = request.getHeader(name);
            if (value != null && !value.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Logs at start whether forwarded identity headers are believed, never the secret. */
    public static void logForwardedTrust() {
        if (!trustForwardedHeaders()) {
            return;
        }
        if (forwardedSecretConfigured()) {
            LOGGER.info(TRUST_FORWARDED_HEADERS_PROPERTY + "=true: X-Forwarded-User/-Groups"
                + " are believed only on requests carrying the gateway's "
                + FORWARDED_SECRET_HEADER + "; other requests that carry them are refused.");
        } else {
            LOGGER.error(TRUST_FORWARDED_HEADERS_PROPERTY + "=true, but " + FORWARDED_SECRET_ENV
                + " is not set (or shorter than " + MIN_FORWARDED_SECRET_LENGTH + " characters):"
                + " X-Forwarded-User/-Groups are NOT believed, and every request carrying them is"
                + " refused. Set " + FORWARDED_SECRET_ENV + " to the same value as the"
                + " authentication gateway's (auth/scripts/init.sh writes it to .env).");
        }
    }

    /** Splits a comma-separated group header into names. Null-safe. */
    public static String[] splitGroups(String header) {
        if (header == null || header.trim().isEmpty()) {
            return new String[0];
        }
        final String[] parts = header.split(",");
        final List<String> groups = new ArrayList<String>();
        for (String part : parts) {
            final String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                groups.add(trimmed);
            }
        }
        return groups.toArray(new String[groups.size()]);
    }

    // -----------------------------------------------------------------------
    // Server-level configuration
    // -----------------------------------------------------------------------

    /**
     * Prefix of the server-level properties. A grant is
     * {@code mondrian.security.<capability>.<value>=<role>,<role>,...}, e.g.
     * {@code mondrian.security.schema.write=Admin}; see
     * {@link Capability#getPropertyName}.
     */
    public static final String PROPERTY_PREFIX = "mondrian.security.";

    /** Property naming the role that callers matching no other role get. */
    public static final String DEFAULT_ROLE_PROPERTY =
        "mondrian.security.defaultRole";

    /**
     * Prefix of the role-centred properties up to 9.3.0-emondrian.86
     * ({@code mondrian.security.role.<role>.<members|capability>}). They are no
     * longer read. A deployment still carrying them is denied every
     * server-level grant until they are rewritten (as for any other
     * malformed {@code mondrian.security.*} key), rather than silently left
     * open because none of the new keys is set.
     */
    public static final String ROLE_PROPERTY_PREFIX = "mondrian.security.role.";

    /**
     * System property naming the security file, e.g.
     * {@code -Demondrian.security.file=/etc/emondrian/security.properties}:
     * the {@code mondrian.security.*} grants in their own file, read again
     * when it changes, so a grant changes without a restart.
     *
     * <p>When it is set, the file is the only source of the grants: the
     * {@code mondrian.security.*} keys of {@code mondrian.properties} and the
     * {@code -D} options are ignored, with one warning. A file that is
     * missing, cannot be read or holds a key other than a grant denies every
     * server-level grant and logs an ERROR, as a misspelled key does: a file
     * named and not usable is a mistake, never "open". When it is not set,
     * the grants come from {@link MondrianProperties} as before.</p>
     *
     * <p>Only grants go in the file. {@link #TRUST_FORWARDED_HEADERS_PROPERTY}
     * says whether the identity a grant is matched against can be believed,
     * so it stays a start-up option and is refused in the file.</p>
     */
    public static final String SECURITY_FILE_PROPERTY = "emondrian.security.file";

    /**
     * Keys already reported as malformed. A permission check runs per request,
     * so without this a single typo would be logged forever.
     */
    private static final Set<String> REPORTED_BAD_KEYS =
        ConcurrentHashMap.newKeySet();

    /** The {@code mondrian.security.*} grants, as configured. */
    private static class ServerGrants {
        /** {@link #DEFAULT_ROLE_PROPERTY}, trimmed; empty when unset. */
        String defaultRole = "";
        /** Grant ({@code "schema.write"}) to the roles it lists. */
        final Map<String, List<String>> roles =
            new LinkedHashMap<String, List<String>>();
        /**
         * Whether a property under the prefix is not a grant: one in the old
         * role-centred format, or a misspelled one. Either was meant to
         * restrict something, so its presence denies every server-level grant
         * rather than leaving the server open.
         */
        boolean invalid;

        /** Whether any grant lists the caller's user name or a group of theirs. */
        boolean lists(Identity identity) {
            if (identity == null) {
                return false;
            }
            for (List<String> names : roles.values()) {
                for (String name : names) {
                    if (identity.isMember(name)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /**
     * Reads the {@code mondrian.security.*} grants, from the security file
     * when {@link #SECURITY_FILE_PROPERTY} names one, else from
     * {@link MondrianProperties}.
     *
     * <p>Read afresh on every check rather than cached: the checks happen
     * only on administrative requests, so a cache here would buy nothing and
     * could answer with a stale rule, which is the worst failure mode a
     * permission check has. The security file is read on every check too, and
     * parsed again only when its bytes changed.</p>
     */
    private static ServerGrants serverGrants() {
        final ServerGrants grants = new ServerGrants();
        final java.util.Properties properties;
        final String file = securityFile();
        if (file == null) {
            properties = MondrianProperties.instance();
        } else {
            properties = SecurityFile.read(file);
            if (properties == null) {
                grants.invalid = true;
                return grants;
            }
        }
        grants.defaultRole =
            properties.getProperty(DEFAULT_ROLE_PROPERTY, "").trim();
        for (String key : properties.stringPropertyNames()) {
            if (!key.startsWith(PROPERTY_PREFIX)
                || key.equals(DEFAULT_ROLE_PROPERTY))
            {
                continue;
            }
            if (key.startsWith(ROLE_PROPERTY_PREFIX)) {
                grants.invalid = true;
                if (REPORTED_BAD_KEYS.add(key)) {
                    LOGGER.error(
                        "ServerPermissions: ignoring property '" + key
                        + "'. Roles are no longer declared as "
                        + ROLE_PROPERTY_PREFIX + "<role>.<capability>;"
                        + " write the grant the other way round, listing"
                        + " roles, users or groups, e.g. "
                        + Capability.SCHEMA_WRITE.getPropertyName()
                        + "=Admin. Until it is rewritten, every server-level"
                        + " grant is denied.");
                }
                continue;
            }
            final String grant = key.substring(PROPERTY_PREFIX.length());
            if (!GRANTS.contains(grant)) {
                grants.invalid = true;
                if (REPORTED_BAD_KEYS.add(key)) {
                    LOGGER.error(
                        "ServerPermissions: ignoring property '" + key
                        + "'. Server-level grants are "
                        + PROPERTY_PREFIX + "<" + String.join("|", GRANTS)
                        + ">=<role>,<role>,... plus "
                        + DEFAULT_ROLE_PROPERTY + ". Until it is fixed, every"
                        + " server-level grant is denied.");
                }
                continue;
            }
            grants.roles.put(
                grant, Arrays.asList(splitGroups(properties.getProperty(key))));
        }
        return grants;
    }

    /** {@link #SECURITY_FILE_PROPERTY}, or null when it is not set. */
    public static String securityFile() {
        final String file = System.getProperty(SECURITY_FILE_PROPERTY);
        return file == null || file.trim().isEmpty() ? null : file.trim();
    }

    /**
     * The security file, read on every call and parsed again when its bytes
     * change. Rereading a file of a few lines per administrative check costs
     * nothing next to the request, and unlike a modification time it cannot
     * miss a change (two edits within the clock's resolution, a file swapped
     * in by rename on a bind mount).
     */
    private static final class SecurityFile {
        /** The bytes last parsed and what they gave; null before the first read. */
        private static byte[] lastBytes;
        private static java.util.Properties lastProperties;
        /** The last problem logged, so a broken file is reported once, not per check. */
        private static String lastProblem;
        private static boolean warnedAboutOtherSources;

        /** The file's grants, or null when it cannot be used (logged). */
        static synchronized java.util.Properties read(String file) {
            final byte[] bytes;
            try {
                bytes = java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get(file));
            } catch (java.io.IOException | RuntimeException e) {
                return problem(
                    "cannot read " + file + " (" + e + ")");
            }
            if (lastBytes != null && Arrays.equals(bytes, lastBytes)) {
                return lastProperties;
            }
            final java.util.Properties properties = new java.util.Properties();
            try {
                properties.load(new java.io.InputStreamReader(
                    new java.io.ByteArrayInputStream(bytes),
                    java.nio.charset.StandardCharsets.UTF_8));
            } catch (java.io.IOException | IllegalArgumentException e) {
                return problem("cannot parse " + file + " (" + e + ")");
            }
            for (String key : properties.stringPropertyNames()) {
                if (!key.startsWith(PROPERTY_PREFIX)) {
                    return problem(
                        "'" + key + "' in " + file + " is not a grant;"
                        + " the file takes only " + PROPERTY_PREFIX
                        + "<right>.<value>=<roles> lines and "
                        + DEFAULT_ROLE_PROPERTY
                        + (key.equals(TRUST_FORWARDED_HEADERS_PROPERTY)
                            ? " (" + key + " is a start-up -D option)"
                            : ""));
                }
            }
            if (!warnedAboutOtherSources) {
                warnedAboutOtherSources = true;
                final List<String> ignored = new ArrayList<String>();
                for (String key
                    : MondrianProperties.instance().stringPropertyNames())
                {
                    if (key.startsWith(PROPERTY_PREFIX)) {
                        ignored.add(key);
                    }
                }
                if (!ignored.isEmpty()) {
                    LOGGER.warn(
                        "ServerPermissions: the grants come from " + file
                        + " (" + SECURITY_FILE_PROPERTY + "); " + ignored
                        + " in mondrian.properties or -D options are"
                        + " ignored.");
                }
            }
            LOGGER.info(
                "ServerPermissions: "
                + (lastProperties == null ? "read " : "reread ") + file
                + changes(lastProperties, properties));
            lastBytes = bytes;
            lastProperties = properties;
            lastProblem = null;
            return properties;
        }

        private static java.util.Properties problem(String problem) {
            if (!problem.equals(lastProblem)) {
                lastProblem = problem;
                LOGGER.error(
                    "ServerPermissions: " + problem
                    + ". Until it is fixed, every server-level grant is"
                    + " denied.");
            }
            // forget the last good bytes too: the same file back must be read again
            lastBytes = null;
            lastProperties = null;
            return null;
        }

        /** ": key old -> new, ..." for the keys that differ. */
        private static String changes(
            java.util.Properties before,
            java.util.Properties after)
        {
            final Set<String> keys = new java.util.TreeSet<String>(
                after.stringPropertyNames());
            if (before != null) {
                keys.addAll(before.stringPropertyNames());
            }
            final StringBuilder buf = new StringBuilder();
            for (String key : keys) {
                final String was =
                    before == null ? null : before.getProperty(key);
                final String is = after.getProperty(key);
                if (was == null ? is == null : was.equals(is)) {
                    continue;
                }
                buf.append(buf.length() == 0 ? ": " : ", ").append(key)
                    .append(' ').append(was == null ? "(none)" : "'" + was + "'")
                    .append(" -> ").append(is == null ? "(none)" : "'" + is + "'");
            }
            return buf.length() == 0 ? " (no change)" : buf.toString();
        }
    }

    /** Every grant suffix: {@code schema.read}, {@code schema.write}, ... */
    private static final Set<String> GRANTS = grantSuffixes();

    private static Set<String> grantSuffixes() {
        final Set<String> grants = new LinkedHashSet<String>();
        for (Capability capability : Capability.values()) {
            grants.add(
                capability.getPropertyName().substring(PROPERTY_PREFIX.length()));
        }
        return grants;
    }

    // -----------------------------------------------------------------------
    // Evaluation
    // -----------------------------------------------------------------------

    /** The outcome of evaluating one level. */
    private enum Decision {
        /** A matching role grants the capability. */
        GRANTED,
        /** The capability is configured at this level, but not granted. */
        DENIED,
        /** Nothing at this level speaks to the capability. */
        UNCONFIGURED
    }

    /**
     * Decides {@code capability} from the {@code mondrian.security.*}
     * properties.
     *
     * <p>A grant lists role names. The caller holds a role if it is their user
     * name or one of their groups (in Keycloak, Active Directory or the
     * container's realm, the name a group has there). A caller none of whose
     * names any grant lists -- anonymous callers included -- holds the role
     * named by {@link #DEFAULT_ROLE_PROPERTY} instead.</p>
     *
     * <p>Each right is decided by its own property alone: with no
     * {@code mondrian.security.logs.read} line, reading logs is not enforced;
     * with one, only the roles it lists hold it -- or those listed by a
     * greater value of the same right ({@code schema.write} holders may read
     * schemas). So a deployment closes exactly the rights it writes down, and
     * {@code defaultRole} on its own closes nothing. Impersonation is the
     * exception, never held unless listed: see {@link #mayImpersonate}.</p>
     */
    private static Decision decideAtServerLevel(
        Identity identity,
        Capability capability)
    {
        final ServerGrants grants = serverGrants();
        return capability == Capability.CACHE_RESET
            ? decideCacheReset(grants, identity)
            : decide(grants, identity, capability);
    }

    /**
     * {@link Capability#CACHE_RESET}: granted by its own line or by
     * {@code database.manage}. Without a line of its own it is not open, as
     * another right would be, but what {@code database.manage} says: a
     * security file from before the right existed must not open the reset to
     * everybody.
     */
    private static Decision decideCacheReset(
        ServerGrants grants, Identity identity)
    {
        final Decision manage =
            decide(grants, identity, Capability.DATABASE_MANAGE);
        final Decision own = decide(grants, identity, Capability.CACHE_RESET);
        return manage == Decision.GRANTED || own == Decision.UNCONFIGURED
            ? manage
            : own;
    }

    private static Decision decide(
        ServerGrants grants,
        Identity identity,
        Capability capability)
    {
        if (grants.invalid) {
            return Decision.DENIED;
        }
        final String own = capability.getPropertyName()
            .substring(PROPERTY_PREFIX.length());
        if (!grants.roles.containsKey(own)) {
            return Decision.UNCONFIGURED;
        }
        final boolean listed = grants.lists(identity);
        final String defaultRole = grants.defaultRole;
        for (String value : capability.satisfyingValues) {
            final List<String> roles =
                grants.roles.get(capability.getAttribute() + "." + value);
            if (roles == null) {
                continue;
            }
            for (String role : roles) {
                if (listed
                    ? identity.isMember(role)
                    : role.equalsIgnoreCase(defaultRole))
                {
                    return Decision.GRANTED;
                }
            }
        }
        return Decision.DENIED;
    }

    /**
     * Whether {@code identity} holds a server-wide {@code capability}: reading
     * logs, editing the catalog registry, installing licenses.
     */
    public static boolean isGrantedAtServerLevel(
        Identity identity,
        Capability capability)
    {
        return decideAtServerLevel(identity, capability) != Decision.DENIED;
    }

    /**
     * Whether {@code identity} may run requests as another user.
     *
     * <p>Stricter than {@link #isGrantedAtServerLevel}: only an explicit
     * {@code mondrian.security.impersonate.allow} listing a role the caller
     * holds grants it. A server with no security configured -- the
     * open Community setup -- grants every other capability to everyone, but
     * granting this one would let any anonymous caller name any user,
     * {@code admin} included, and take over that user's rights.</p>
     */
    public static boolean mayImpersonate(Identity identity) {
        return decideAtServerLevel(identity, Capability.IMPERSONATE)
            == Decision.GRANTED;
    }

    /**
     * Whether {@code identity} administers dashboards
     * ({@code mondrian.security.dashboard.manage}). Explicit only, like
     * {@link #mayImpersonate}: with no line nobody holds it, because on an
     * open server "everyone administers" would hand every user every other
     * user's dashboards. The Dashboard application decides the same way from
     * the same file.
     */
    public static boolean mayManageDashboards(Identity identity) {
        return decideAtServerLevel(identity, Capability.DASHBOARD_MANAGE)
            == Decision.GRANTED;
    }

    // -----------------------------------------------------------------------
    // Role matching within a schema
    // -----------------------------------------------------------------------

    /**
     * Returns the roles of {@code xmlSchema} that {@code identity} is a member
     * of, by matching {@code <RoleMember name="..."/>} against the caller's
     * user name and groups.
     *
     * <p>If the caller matches no role, the schema's {@code defaultRole} is
     * returned instead, so that anonymous and unrecognized callers are governed
     * by whatever that role permits. Returns an empty list if there is no match
     * and no default role.</p>
     *
     * <p>This is the matching that {@code XmlaHandler} performs when choosing a
     * connection's data roles; it lives here so that data access and
     * administrative access resolve identically.</p>
     */
    public static List<MondrianDef.Role> matchRoles(
        MondrianDef.Schema xmlSchema,
        Identity identity)
    {
        return matchRoles(xmlSchema, identity, true);
    }

    /**
     * As {@link #matchRoles(MondrianDef.Schema, Identity)}, but with control
     * over the {@code defaultRole} fallback.
     *
     * <p>Data access passes {@code false}: the engine already substitutes the
     * schema's default role for a connection that names none
     * ({@link mondrian.rolap.RolapSchema#getDefaultRole}), so returning it here
     * as well would be redundant. Administrative access passes {@code true},
     * since there is no such substitution behind it.</p>
     */
    public static List<MondrianDef.Role> matchRoles(
        MondrianDef.Schema xmlSchema,
        Identity identity,
        boolean applyDefaultRole)
    {
        final List<MondrianDef.Role> matched = new ArrayList<MondrianDef.Role>();
        if (xmlSchema == null || xmlSchema.roles == null) {
            return matched;
        }
        if (identity != null) {
            for (MondrianDef.Role role : xmlSchema.roles) {
                if (role.members == null) {
                    continue;
                }
                for (MondrianDef.RoleMember member : role.members) {
                    if (member.name != null
                        && identity.isMember(member.name.trim()))
                    {
                        matched.add(role);
                        break;
                    }
                }
            }
        }
        if (applyDefaultRole
            && matched.isEmpty()
            && xmlSchema.defaultRole != null)
        {
            for (MondrianDef.Role role : xmlSchema.roles) {
                if (xmlSchema.defaultRole.equals(role.name)) {
                    matched.add(role);
                    break;
                }
            }
        }
        return matched;
    }

    /** Names of the roles {@code identity} resolves to, for {@code XmlaHandler}. */
    /**
     * The name of a built-in role that grants nothing: every schema answers it
     * ({@link mondrian.rolap.RolapSchema#lookupRole}) with a role under which
     * the catalog shows no cube. Engine .124.
     */
    public static final String NO_ACCESS_ROLE = "#no-access";

    /**
     * {@code false} turns {@link #dataRoleNames}' rule off: a named user whom no
     * role of a schema with roles names gets the schema's default role again,
     * which without a declared {@code defaultRole} is everything. Default on.
     */
    public static final String NO_ROLE_NO_ACCESS_PROPERTY =
        "mondrian.security.noRoleNoAccess";

    public static boolean noRoleNoAccess() {
        return !"false".equalsIgnoreCase(
            System.getProperty(NO_ROLE_NO_ACCESS_PROPERTY, "true").trim());
    }

    /**
     * The data roles of a connection for {@code identity}: the schema roles
     * that name the user or one of their groups. Engine .124 (agent-access
     * security audit, M5): when none does, the caller is a named user, and the
     * schema declares roles but no {@code defaultRole}, the answer is
     * {@link #NO_ACCESS_ROLE}: the engine's default role, which is everything,
     * let a user the schema's author left out of every role read all its data.
     * A schema with no roles stays open to everybody (D3: nothing declared,
     * nothing enforced), and so does one whose {@code defaultRole} says what
     * everybody else gets. An anonymous caller keeps the default role. Empty
     * when the engine's default applies. XML/A, MCP and the REST API ask here.
     */
    public static List<String> dataRoleNames(
        MondrianDef.Schema xmlSchema,
        Identity identity)
    {
        final List<String> names = matchRoleNames(xmlSchema, identity, false);
        if (names.isEmpty()
            && identity != null
            && identity != ANONYMOUS
            && xmlSchema != null
            && xmlSchema.defaultRole == null
            && xmlSchema.roles != null
            && xmlSchema.roles.length > 0
            && noRoleNoAccess())
        {
            return Collections.singletonList(NO_ACCESS_ROLE);
        }
        return names;
    }

    public static List<String> matchRoleNames(
        MondrianDef.Schema xmlSchema,
        Identity identity,
        boolean applyDefaultRole)
    {
        final List<String> names = new ArrayList<String>();
        for (MondrianDef.Role role
            : matchRoles(xmlSchema, identity, applyDefaultRole))
        {
            names.add(role.name);
        }
        return names;
    }

    /**
     * Decides {@code capability} from one schema's own roles, i.e. from the
     * {@code schemaAccess} attribute of {@code <Role>}. Only the catalog-scoped
     * capabilities can be granted this way.
     */
    private static Decision decideAtCatalogLevel(
        MondrianDef.Schema xmlSchema,
        Identity identity,
        Capability capability)
    {
        if (!capability.isCatalogScoped()
            || xmlSchema == null
            || xmlSchema.roles == null)
        {
            return Decision.UNCONFIGURED;
        }
        boolean declared = false;
        for (MondrianDef.Role role : xmlSchema.roles) {
            if (role.schemaAccess != null) {
                declared = true;
                break;
            }
        }
        if (!declared) {
            return Decision.UNCONFIGURED;
        }
        for (MondrianDef.Role role : matchRoles(xmlSchema, identity)) {
            if (capability.satisfiedBy(role.schemaAccess)) {
                return Decision.GRANTED;
            }
        }
        return Decision.DENIED;
    }

    /**
     * Whether {@code identity} holds {@code capability} on the catalog described
     * by {@code xmlSchema}.
     *
     * <p>The two levels compose the way roles already do: the most permissive
     * answer wins, so a schema may grant access the server-level configuration
     * does not, and vice versa. Access is left unenforced only when
     * <em>neither</em> level configures the capability -- which means a
     * server-level {@code schema} grant also decides catalogs whose own schema
     * says nothing, including ones added later.</p>
     */
    public static boolean isGranted(
        MondrianDef.Schema xmlSchema,
        Identity identity,
        Capability capability)
    {
        final Decision catalog =
            decideAtCatalogLevel(xmlSchema, identity, capability);
        if (catalog == Decision.GRANTED) {
            return true;
        }
        final Decision server = decideAtServerLevel(identity, capability);
        if (server == Decision.GRANTED) {
            return true;
        }
        return catalog == Decision.UNCONFIGURED
            && server == Decision.UNCONFIGURED;
    }

    /** As {@link #isGranted(MondrianDef.Schema, Identity, Capability)}. */
    public static boolean isGranted(
        RolapSchema schema,
        Identity identity,
        Capability capability)
    {
        return isGranted(
            schema == null ? null : schema.getXMLSchema(),
            identity,
            capability);
    }

    /**
     * Whether {@code identity} holds {@code capability} on the catalog named
     * {@code catalogName} in the web application's
     * {@code /WEB-INF/datasources.xml}.
     *
     * <p>This is the variant for endpoints that have no OLAP connection to work
     * from -- the MCP schema tools. It reads the role declarations straight out
     * of the schema file rather than loading the catalog, so it answers the same
     * way on a server that has not served a query yet as on a warm one.</p>
     *
     * <p>If the schema file cannot be read, the server-level configuration
     * decides alone: an unreadable file must not silently grant what it might
     * have denied, but neither should it lock an administrator out of the very
     * tool they would use to repair it.</p>
     */
    public static boolean isGrantedForCatalog(
        ServletContext context,
        String catalogName,
        Identity identity,
        Capability capability)
    {
        final MondrianDef.Schema xmlSchema = schemaOfCatalog(context, catalogName);
        if (xmlSchema == null) {
            LOGGER.warn(
                "ServerPermissions: no readable schema for catalog '"
                + catalogName + "'; deciding " + capability.describe()
                + " from the server-level configuration alone.");
            return isGrantedAtServerLevel(identity, capability);
        }
        return isGranted(xmlSchema, identity, capability);
    }

    // -----------------------------------------------------------------------
    // Reading schemas without a connection
    // -----------------------------------------------------------------------

    /** Cache of parsed schema files, keyed by path; invalidated by mtime/size. */
    private static final Map<String, CachedSchema> SCHEMA_CACHE =
        new ConcurrentHashMap<String, CachedSchema>();

    private static class CachedSchema {
        final long lastModified;
        final long length;
        final MondrianDef.Schema schema;

        CachedSchema(long lastModified, long length, MondrianDef.Schema schema) {
            this.lastModified = lastModified;
            this.length = length;
            this.schema = schema;
        }
    }

    /**
     * Parses the schema file that {@code /WEB-INF/datasources.xml} names for
     * {@code catalogName}. Only the role declarations are of interest, so the
     * file is parsed as XML rather than loaded as a catalog: no SQL connection
     * is opened and no validation is performed, which keeps this usable from a
     * servlet that has no OLAP connection of its own.
     */
    private static MondrianDef.Schema schemaOfCatalog(
        ServletContext context,
        String catalogName)
    {
        if (context == null || catalogName == null) {
            return null;
        }
        final DataSourcesConfig.DataSources dataSources =
            dataSourcesOf(context);
        if (dataSources == null || dataSources.dataSources == null) {
            return null;
        }
        for (DataSourcesConfig.DataSource dataSource
            : dataSources.dataSources)
        {
            if (dataSource.catalogs == null
                || dataSource.catalogs.catalogs == null)
            {
                continue;
            }
            for (DataSourcesConfig.Catalog catalog
                : dataSource.catalogs.catalogs)
            {
                if (catalogName.equals(catalog.name)) {
                    return schemaOf(context, catalog.definition);
                }
            }
        }
        return null;
    }

    private static DataSourcesConfig.DataSources dataSourcesOf(
        ServletContext context)
    {
        InputStream in = null;
        try {
            in = context.getResourceAsStream("/WEB-INF/datasources.xml");
            if (in == null) {
                return null;
            }
            final Parser parser = XOMUtil.createDefaultParser();
            final DOMWrapper def = parser.parse(in);
            return new DataSourcesConfig.DataSources(def);
        } catch (Exception e) {
            LOGGER.warn(
                "ServerPermissions: could not read /WEB-INF/datasources.xml", e);
            return null;
        } finally {
            close(in);
        }
    }

    private static MondrianDef.Schema schemaOf(
        ServletContext context,
        String definition)
    {
        if (definition == null || definition.trim().isEmpty()) {
            return null;
        }
        String path = definition.trim();
        // Catalog definitions are webapp-relative ("/WEB-INF/schema/X.xml") in
        // the deployments this serves, but an absolute file path is accepted
        // too, as DriverManager-style connect strings use one.
        if (path.startsWith("/")) {
            final String realPath = context.getRealPath(path);
            if (realPath != null) {
                path = realPath;
            }
        }
        final File file = new File(path);
        if (!file.isFile()) {
            return null;
        }
        final CachedSchema cached = SCHEMA_CACHE.get(file.getPath());
        if (cached != null
            && cached.lastModified == file.lastModified()
            && cached.length == file.length())
        {
            return cached.schema;
        }
        InputStream in = null;
        try {
            final long lastModified = file.lastModified();
            final long length = file.length();
            in = new FileInputStream(file);
            final Parser parser = XOMUtil.createDefaultParser();
            final MondrianDef.Schema schema =
                new MondrianDef.Schema(parser.parse(in));
            SCHEMA_CACHE.put(
                file.getPath(),
                new CachedSchema(lastModified, length, schema));
            return schema;
        } catch (Exception e) {
            LOGGER.warn(
                "ServerPermissions: could not read schema file " + path, e);
            return null;
        } finally {
            close(in);
        }
    }

    private static void close(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Exception e) {
                // ignore
            }
        }
    }

    /**
     * The message to report when a capability is missing. Names the capability
     * in the form it is declared in, so that whoever sees it knows what to
     * grant -- and, for the catalog-scoped one, both places it can be granted.
     */
    public static String denialMessage(Identity identity, Capability capability) {
        final String who = identity == null || identity.getUser() == null
            ? "The anonymous user"
            : "User '" + identity.getUser() + "'";
        final StringBuilder buf = new StringBuilder();
        buf.append(who)
            .append(" is not granted ")
            .append(capability.describe())
            .append(" by any role. ");
        if (capability.isCatalogScoped()) {
            buf.append("Add schemaAccess=\"")
                .append(capability.getRequiredValue())
                .append("\" to a <Role> the user is a member of, or to the")
                .append(" schema's defaultRole; or grant it for every catalog")
                .append(" by listing the user, one of their groups or ")
                .append(DEFAULT_ROLE_PROPERTY)
                .append(" in ")
                .append(capability.getPropertyName())
                .append(" in ").append(grantSource()).append('.');
        } else {
            buf.append("This is a server-wide capability: list the user, one")
                .append(" of their groups, or the role named in ")
                .append(DEFAULT_ROLE_PROPERTY)
                .append(", in ")
                .append(capability.getPropertyName());
            if (capability == Capability.CACHE_RESET) {
                buf.append(" or ")
                    .append(Capability.DATABASE_MANAGE.getPropertyName());
            }
            buf.append(" in ").append(grantSource())
                .append(". It cannot be granted in a")
                .append(" schema file, which is itself editable through the")
                .append(" server.");
        }
        return buf.toString();
    }

    /**
     * Where an administrator writes a grant on this server: the security file,
     * by its name (its folder is a path inside the container), or
     * mondrian.properties when there is none.
     */
    private static String grantSource() {
        final String file = securityFile();
        return file == null
            ? "mondrian.properties"
            : "the server's security file ("
                + new java.io.File(file).getName() + ")";
    }
}

// End ServerPermissions.java
