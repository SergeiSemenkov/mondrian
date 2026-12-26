/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2003-2005 Julian Hyde
// Copyright (C) 2005-2018 Hitachi Vantara
// Copyright (C) 2019 Topsoft
// Copyright (C) 2020-2025 Sergei Semenkov
// Copyright (C) 2023 Riccardo Gusmeroli

// All Rights Reserved.
*/
package mondrian.xmla;

import mondrian.olap.*;
import mondrian.olap4j.IMondrianOlap4jProperty;
import mondrian.olap4j.MondrianOlap4jConnection;
import mondrian.rolap.SqlStatement;
import mondrian.server.FileRepository;
import mondrian.server.ServerPermissions;
import mondrian.util.CompositeList;
import mondrian.xmla.impl.DefaultSaxWriter;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import mondrian.server.Session;

import org.olap4j.*;
import org.olap4j.Cell;
import org.olap4j.Position;
import org.olap4j.impl.Olap4jUtil;
import org.olap4j.metadata.*;
import org.olap4j.metadata.Cube;
import org.olap4j.metadata.Dimension;
import org.olap4j.metadata.Hierarchy;
import org.olap4j.metadata.Level;
import org.olap4j.metadata.Member;
import org.olap4j.metadata.Property;
import org.olap4j.metadata.Property.StandardCellProperty;
import org.olap4j.metadata.Property.StandardMemberProperty;

import org.olap4j.metadata.Schema;
import org.xml.sax.SAXException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.*;
import java.util.*;
import java.util.Date;

import static mondrian.xmla.XmlaConstants.*;
import static org.olap4j.metadata.XmlaConstants.*;

import mondrian.rolap.RolapDrillThroughAction;
import mondrian.rolap.RolapDrillThroughColumn;
import mondrian.rolap.RolapSchema;

import mondrian.server.Locus;

/**
 * An <code>XmlaHandler</code> responds to XML for Analysis (XML/A) requests.
 *
 * @author jhyde, Gang Chen
 * @since 27 April, 2003
 */
public class XmlaHandler {
    private static final Logger LOGGER = LogManager.getLogger(XmlaHandler.class);

    /**
     * The caller of an XML/A request, for role matching. Built from the
     * authenticated user and groups an {@link XmlaRequestCallback} put on the
     * request; anonymous when no callback is configured.
     */
    static ServerPermissions.Identity identityOf(XmlaRequest request) {
        final ServerPermissions.Identity caller =
            ServerPermissions.identity(
                request.getAuthenticatedUser(),
                request.getAuthenticatedUserGroups());
        final String effectiveUser = request.getProperties() == null
            ? null
            : request.getProperties().get(
                PropertyDefinition.EffectiveUserName.name());
        if (effectiveUser == null || effectiveUser.trim().isEmpty()) {
            return caller;
        }
        if (ServerPermissions.mayImpersonate(caller)) {
            // The effective user is known by name only: the gateway sends the
            // viewer's UPN and no groups, so it matches <RoleMember>s and
            // server-role members that name the user.
            return ServerPermissions.identity(effectiveUser.trim(), null);
        }
        // Not trusted to impersonate: run as the caller, which can only be
        // as much as the caller could do anyway. Rejecting instead would break
        // every Power BI report served through a gateway until the gateway's
        // account is authenticated and granted the right.
        final String callerName =
            caller.getUser() == null ? "anonymous" : caller.getUser();
        if (UNTRUSTED_IMPERSONATORS.size() < 1000
            && UNTRUSTED_IMPERSONATORS.add(callerName))
        {
            // Once per caller: a gateway sends the property on every request.
            // The effective user's name is left out because it names a person.
            LOGGER.warn(
                "EffectiveUserName ignored for caller '" + callerName
                + "', who is not granted "
                + ServerPermissions.Capability.IMPERSONATE.getPropertyName()
                + "; requests run as the caller.");
        }
        return caller;
    }

    /** Callers already warned about an ignored {@code EffectiveUserName}. */
    private static final java.util.Set<String> UNTRUSTED_IMPERSONATORS =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Applies the XML/A {@code Roles} property: narrows the roles the caller
     * resolved to down to the ones it names. Only narrows -- naming a role the
     * user is not a member of grants nothing, as in Analysis Services -- and
     * fails readably when none of the named roles is held, rather than running
     * the request with more access than was asked for.
     *
     * @param held Roles the caller resolved to, the schema's default role
     *     already substituted when it matched none
     * @return The roles to run with, or {@code held} itself if no
     *     {@code Roles} property was sent
     */
    static List<String> restrictToRequestedRoles(
        XmlaRequest request,
        ServerPermissions.Identity identity,
        List<String> held)
        throws XmlaException
    {
        final String requested = request.getProperties() == null
            ? null
            : request.getProperties().get(PropertyDefinition.Roles.name());
        if (requested == null || requested.trim().isEmpty()) {
            return held;
        }
        final List<String> kept = new ArrayList<String>();
        for (String name : ServerPermissions.splitGroups(requested)) {
            for (String role : held) {
                if (role.equalsIgnoreCase(name) && !kept.contains(role)) {
                    kept.add(role);
                }
            }
        }
        if (kept.isEmpty()) {
            final String who = identity.getUser() == null
                ? "The anonymous user"
                : "User '" + identity.getUser() + "'";
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_ACCESS_DENIED_CODE,
                HSB_ACCESS_DENIED_FAULT_FS,
                new SecurityException(
                    who + " is not a member of any role named in the Roles"
                    + " property ('" + requested.trim() + "')."));
        }
        return kept;
    }

    /**
     * Throws unless the caller holds {@code capability} on {@code schema}, for
     * the capabilities that are scoped to one catalog.
     */
    static void checkServerPermission(
        mondrian.rolap.RolapSchema schema,
        XmlaRequest request,
        ServerPermissions.Capability capability)
        throws XmlaException
    {
        final ServerPermissions.Identity identity = identityOf(request);
        if (!ServerPermissions.isGranted(schema, identity, capability)) {
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_ACCESS_DENIED_CODE,
                HSB_ACCESS_DENIED_FAULT_FS,
                new SecurityException(
                    ServerPermissions.denialMessage(identity, capability)));
        }
    }

    /**
     * Throws unless the caller holds {@code capability}, for the capabilities
     * that are server-wide rather than scoped to one catalog. Those are granted
     * only by the {@code mondrian.security.*} properties -- never by a schema,
     * which the server itself can be made to rewrite.
     */
    static void checkServerPermission(
        XmlaRequest request,
        ServerPermissions.Capability capability)
        throws XmlaException
    {
        final ServerPermissions.Identity identity = identityOf(request);
        if (!ServerPermissions.isGrantedAtServerLevel(identity, capability)) {
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_ACCESS_DENIED_CODE,
                HSB_ACCESS_DENIED_FAULT_FS,
                new SecurityException(
                    ServerPermissions.denialMessage(identity, capability)));
        }
    }

    /**
     * Name of property used by JDBC to hold user name.
     */
    private static final String JDBC_USER = "user";

    /**
     * Name of property used by JDBC to hold password.
     */
    private static final String JDBC_PASSWORD = "password";

    public static final String USER_ID = "userid";

    /**
     * Name of property used by JDBC to hold locale. It is not hard-wired into
     * DriverManager like "user" and "password", but we do expect any olap4j
     * driver that supports i18n to use this property name.
     */
    public static final String JDBC_LOCALE = "locale";

    final ConnectionFactory connectionFactory;
    private final String prefix;

    public static XmlaExtra getExtra(OlapConnection connection) {
        try {
            final XmlaExtra extra = connection.unwrap(XmlaExtra.class);
            if (extra != null) {
                return extra;
            }
        } catch (SQLException e) {
            // Connection cannot provide an XmlaExtra. Fall back and give a
            // default implementation.
        } catch (UndeclaredThrowableException ute) {
            //
            // Note: this is necessary because we use a dynamic proxy for the
            // connection.
            // I could not catch and un-wrap the Undeclared Throwable within
            // the proxy.
            // The exception comes out here and I couldn't find any better
            // ways to deal with it.
            //
            // The undeclared throwable contains an Invocation Target Exception
            // which in turns contains the real exception thrown by the "unwrap"
            // method, for example OlapException.
            //

            Throwable cause = ute.getCause();
            if (cause instanceof InvocationTargetException) {
                cause = cause.getCause();
            }

            // this maintains the original behaviour: don't catch exceptions
            // that are not subclasses of SQLException

            if (! (cause instanceof SQLException)) {
                throw ute;
            }
        }
        return new XmlaExtraImpl();
    }

    /**
     * Returns a new OlapConnection opened with the credentials specified in the
     * XMLA request or an existing connection if one can be found associated
     * with the request session id.
     *
     * @param request Request
     * @param propMap Extra properties
     */
    public OlapConnection getConnection(
        XmlaRequest request,
        Map<String, String> propMap) throws OlapException
    {
        String sessionId = request.getSessionId();
        if (sessionId == null) {
            // With a Simba O2X Client session ID is only null when
            // serving "discover datasources".
            //
            // Let's have a magic ID for the non-authenticated session.
            //
            // REVIEW: Security hole?
            sessionId = "<no_session>";
        }
        LOGGER.debug(
            "Creating new connection for user [" + request.getUsername()
            + "] and session [" + sessionId + "]");

        Properties props = new Properties();
        props.put("sessionId", sessionId);
        for (Map.Entry<String, String> entry : propMap.entrySet()) {
            props.put(entry.getKey(), entry.getValue());
        }
        if (request.getUsername() != null) {
            props.put(JDBC_USER, request.getUsername());
        }
        if (request.getPassword() != null) {
            props.put(JDBC_PASSWORD, request.getPassword());
        }
        if (request.getAuthenticatedUser() != null) {
            props.put(USER_ID, request.getAuthenticatedUser());
        }

        final String databaseName =
           request
               .getProperties()
                   .get(PropertyDefinition.DataSourceInfo.name());

        String catalogName =
            request
                .getProperties()
                    .get(PropertyDefinition.Catalog.name());

        final String cubeName =
                request
                        .getProperties()
                        .get("Cube");

        if (catalogName == null
            && request.getMethod() == Method.DISCOVER
            && request.getRestrictions().containsKey(
                Property.StandardMemberProperty
                    .CATALOG_NAME.name()))
        {
            Object restriction =
                request.getRestrictions().get(
                    Property.StandardMemberProperty
                        .CATALOG_NAME.name());
            if (restriction instanceof List) {
                final List requiredValues = (List) restriction;
                catalogName =
                    String.valueOf(
                        requiredValues.get(0));
            } else {
                throw Util.newInternal(
                    "unexpected restriction type: " + restriction.getClass());
            }
        }

        if (catalogName != null) {
            props.put(Property.StandardMemberProperty.CATALOG_NAME.name(), catalogName);
        }

        if (cubeName != null) {
            props.put("Cube", cubeName);
        }

        final Session ownSession = Session.getWithoutCheck(sessionId);
        if (ownSession != null && ownSession.usesOwnCopy(catalogName)) {
            props.put(mondrian.rolap.RolapConnectionProperties.SharedSession.name(), "false");
        }

        OlapConnection connection = getConnection(
                databaseName,
                catalogName,
                request.getRoleName(),
                props );

        final ServerPermissions.Identity identity = identityOf(request);
        final String requestedRoles =
            request.getProperties().get(PropertyDefinition.Roles.name());
        if (identity != ServerPermissions.ANONYMOUS
            || (requestedRoles != null && !requestedRoles.trim().isEmpty()))
        {
            RolapSchema rolapSchema = ((MondrianOlap4jConnection)connection).getMondrianConnection().getSchema();

            // The engine substitutes the schema's defaultRole for a connection
            // that names no role, so only explicit matches are set here --
            // unless a Roles property has to narrow them, which needs the
            // default role spelled out to have something to narrow.
            // Engine .124: a named user no role names gets no access where the
            // schema has roles but no defaultRole (ServerPermissions.dataRoleNames).
            List<String> roles = ServerPermissions.dataRoleNames(
                rolapSchema.getXMLSchema(), identity);
            final boolean noAccess = roles.equals(
                Collections.singletonList(ServerPermissions.NO_ACCESS_ROLE));
            if (!noAccess && requestedRoles != null && !requestedRoles.trim().isEmpty()) {
                if (roles.isEmpty()) {
                    roles = ServerPermissions.matchRoleNames(
                        rolapSchema.getXMLSchema(), identity, true);
                }
                roles = restrictToRequestedRoles(request, identity, roles);
            }
            if(roles.size() > 0) {
                ((MondrianOlap4jConnection) connection).setRoleNames(roles);
            }
        }
        String localeIdentifier = request.getProperties().get("LocaleIdentifier");
        Locale locale = XmlaUtil.convertToLocale( localeIdentifier );
        if (locale != null) {
            connection.setLocale(locale);
        }

        Session session = Session.getWithoutCheck(sessionId);

        // MDX Compatibility: 1 (Excel's) shows a ragged hierarchy's hidden
        // members, as SSAS does, so the hierarchy looks balanced to a client
        // that lays a pivot out level by level.
        String mdxCompatibility = request.getProperties().get(
            PropertyDefinition.DbpropMsmdMDXCompatibility.name());
        if (session != null) {
            if (mdxCompatibility != null) {
                session.setMdxCompatibility(mdxCompatibility);
            } else {
                mdxCompatibility = session.getMdxCompatibility();
            }
        }
        if (mdxCompatibility != null
            && connection instanceof MondrianOlap4jConnection)
        {
            ((MondrianOlap4jConnection) connection).getMondrianConnection()
                .setExposePlaceholderMembers(
                    mondrian.rolap.RolapConnection.exposesPlaceholderMembers(
                        mdxCompatibility));
        }

        if (session != null) {
            connection.setScenario(session.getScenario());
            // Who is on this session, and against what. Recorded here because
            // BeginSession is handled before the request is authenticated, so
            // the session itself cannot know either at creation. Reported by
            // DISCOVER_SESSIONS.
            session.noteRequest(
                request.getAuthenticatedUser() != null
                    ? request.getAuthenticatedUser()
                    : request.getUsername(),
                catalogName);
        }

        return connection;
    }

    private enum SetType {
        ROW_SET,
        MD_DATA_SET
    }

    private static final String EMPTY_ROW_SET_XML_SCHEMA =
        computeEmptyXsd(SetType.ROW_SET);

    private static final String MD_DATA_SET_XML_SCHEMA =
        computeXsd(SetType.MD_DATA_SET);

    private static final String EMPTY_MD_DATA_SET_XML_SCHEMA =
        computeEmptyXsd(SetType.MD_DATA_SET);

    private static final String NS_XML_SQL =
        "urn:schemas-microsoft-com:xml-sql";

    //
    // Some xml schema data types.
    //
    public static final String XSD_BOOLEAN = "xsd:boolean";
    public static final String XSD_STRING = "xsd:string";
    public static final String XSD_DATE_TIME = "xsd:dateTime";
    public static final String XSD_UNSIGNED_INT = "xsd:unsignedInt";

    public static final String XSD_BYTE = "xsd:byte";
    public static final byte XSD_BYTE_MAX_INCLUSIVE = 127;
    public static final byte XSD_BYTE_MIN_INCLUSIVE = -128;

    public static final String XSD_SHORT = "xsd:short";
    public static final short XSD_SHORT_MAX_INCLUSIVE = 32767;
    public static final short XSD_SHORT_MIN_INCLUSIVE = -32768;

    public static final String XSD_INT = "xsd:int";
    public static final int XSD_INT_MAX_INCLUSIVE = 2147483647;
    public static final int XSD_INT_MIN_INCLUSIVE = -2147483648;

    public static final String XSD_LONG = "xsd:long";
    public static final long XSD_LONG_MAX_INCLUSIVE = 9223372036854775807L;
    public static final long XSD_LONG_MIN_INCLUSIVE = -9223372036854775808L;

    // xsd:double: IEEE 64-bit floating-point
    public static final String XSD_DOUBLE = "xsd:double";

    public static final String XSD_FLOAT = "xsd:float";

    // xsd:decimal: Decimal numbers (BigDecimal)
    public static final String XSD_DECIMAL = "xsd:decimal";

    // xsd:integer: Signed integers of arbitrary length (BigInteger)
    public static final String XSD_INTEGER = "xsd:integer";

    public static boolean isValidXsdInt(long l) {
        return (l <= XSD_INT_MAX_INCLUSIVE) && (l >= XSD_INT_MIN_INCLUSIVE);
    }

    /**
     * Takes a DataType String (null, Integer, Numeric or non-null)
     * and Value Object (Integer, Double, String, other) and
     * canonicalizes them to XSD data type and corresponding object.
     * <p>
     * If the input DataType is Integer, then it attempts to return
     * an XSD_INT with value java.lang.Integer (and failing that an
     * XSD_LONG (java.lang.Long) or XSD_INTEGER (java.math.BigInteger)).
     * Worst case is the value loses precision with any integral
     * representation and must be returned as a decimal type (Double
     * or java.math.BigDecimal).
     * <p>
     * If the input DataType is Decimal, then it attempts to return
     * an XSD_DOUBLE with value java.lang.Double (and failing that an
     * XSD_DECIMAL (java.math.BigDecimal)).
     */
    static class ValueInfo {

        /**
         * Returns XSD_INT, XSD_DOUBLE, XSD_STRING or null.
         *
         * @param dataType null, Integer, Numeric or non-null.
         * @return Returns the suggested XSD type for a given datatype
         */
        static String getValueTypeHint(final String dataType) {
            if (dataType != null) {
                return (dataType.equals("Integer"))
                    ? XSD_INT
                    : ((dataType.equals("Numeric"))
                        ? XSD_DOUBLE
                        : XSD_STRING);
            } else {
                return null;
            }
        }

        String valueType;
        Object value;
        boolean isDecimal;

        ValueInfo(final String dataType, final Object inputValue) {
            final String valueTypeHint = getValueTypeHint(dataType);

            // This is a hint: should it be a string, integer or decimal type.
            // In the following, if the hint is integer, then there is
            // an attempt that the value types
            // be XSD_INT, XST_LONG, or XSD_INTEGER (but they could turn
            // out to be XSD_DOUBLE or XSD_DECIMAL if precision is loss
            // with the integral formats). It the hint is a decimal type
            // (double, float, decimal), then a XSD_DOUBLE or XSD_DECIMAL
            // is returned.
            if (valueTypeHint != null) {
                // The value type is a hint. If the value can be
                // converted to the data type without precision loss, ok;
                // otherwise value data type must be adjusted.

                if (valueTypeHint.equals(XSD_STRING)) {
                    // For String types, nothing to do.
                    this.valueType = valueTypeHint;
                    this.value = inputValue;
                    this.isDecimal = false;

                } else if (valueTypeHint.equals(XSD_INT)) {
                    // If valueTypeHint is XSD_INT, then see if value can be
                    // converted to (first choice) integer, (second choice),
                    // long and (last choice) BigInteger - otherwise must
                    // use double/decimal.

                    // Most of the time value ought to be an Integer so
                    // try it first
                    if (inputValue instanceof Integer) {
                        // For integer, its already the right type
                        this.valueType = valueTypeHint;
                        this.value = inputValue;
                        this.isDecimal = false;

                    } else if (inputValue instanceof Byte) {
                        this.valueType = XSD_BYTE;
                        this.value = inputValue;
                        this.isDecimal = false;

                    } else if (inputValue instanceof Short) {
                        this.valueType = XSD_SHORT;
                        this.value = inputValue;
                        this.isDecimal = false;

                    } else if (inputValue instanceof Long) {
                        // See if it can be an integer or long
                        long lval = (Long) inputValue;
                        setValueAndType(lval);

                    } else if (inputValue instanceof BigInteger) {
                        BigInteger bi = (BigInteger) inputValue;
                        // See if it can be an integer or long
                        long lval = bi.longValue();
                        if (bi.equals(BigInteger.valueOf(lval))) {
                            // It can be converted from BigInteger to long
                            // without loss of precision.
                            setValueAndType(lval);
                        } else {
                            // It can not be converted to a long.
                            this.valueType = XSD_INTEGER;
                            this.value = inputValue;
                            this.isDecimal = false;
                        }

                    } else if (inputValue instanceof Float) {
                        Float f = (Float) inputValue;
                        // See if it can be an integer or long
                        long lval = f.longValue();
                        if (f.equals(new Float(lval))) {
                            // It can be converted from double to long
                            // without loss of precision.
                            setValueAndType(lval);

                        } else {
                            // It can not be converted to a long.
                            this.valueType = XSD_FLOAT;
                            this.value = inputValue;
                            this.isDecimal = true;
                        }

                    } else if (inputValue instanceof Double) {
                        Double d = (Double) inputValue;
                        // See if it can be an integer or long
                        long lval = d.longValue();
                        if (d.equals(new Double(lval))) {
                            // It can be converted from double to long
                            // without loss of precision.
                            setValueAndType(lval);

                        } else {
                            // It can not be converted to a long.
                            this.valueType = XSD_DOUBLE;
                            this.value = inputValue;
                            this.isDecimal = true;
                        }

                    } else if (inputValue instanceof BigDecimal) {
                        // See if it can be an integer or long
                        BigDecimal bd = (BigDecimal) inputValue;
                        try {
                            // Can it be converted to a long
                            // Throws ArithmeticException on conversion failure.
                            // The following line is only available in
                            // Java5 and above:
                            //long lval = bd.longValueExact();
                            long lval = bd.longValue();

                            setValueAndType(lval);
                        } catch (ArithmeticException ex) {
                            // No, it can not be converted to long

                            try {
                                // Can it be an integer
                                BigInteger bi = bd.toBigIntegerExact();
                                this.valueType = XSD_INTEGER;
                                this.value = bi;
                                this.isDecimal = false;
                            } catch (ArithmeticException ex1) {
                                // OK, its a decimal
                                this.valueType = XSD_DECIMAL;
                                this.value = inputValue;
                                this.isDecimal = true;
                            }
                        }

                    } else if (inputValue instanceof Number) {
                        // Don't know what Number type we have here.
                        // Note: this could result in precision loss.
                        this.value = ((Number) inputValue).longValue();
                        this.valueType = valueTypeHint;
                        this.isDecimal = false;

                    } else {
                        // Who knows what we are dealing with,
                        // hope for the best?!?
                        this.valueType = valueTypeHint;
                        this.value = inputValue;
                        this.isDecimal = false;
                    }

                } else if (valueTypeHint.equals(XSD_DOUBLE)) {
                    // The desired type is double.

                    // Most of the time value ought to be an Double so
                    // try it first
                    if (inputValue instanceof Double) {
                        // For Double, its already the right type
                        this.valueType = valueTypeHint;
                        this.value = inputValue;
                        this.isDecimal = true;

                    } else if (inputValue instanceof Byte
                        || inputValue instanceof Short
                        || inputValue instanceof Integer
                        || inputValue instanceof Long)
                    {
                        // Convert from byte/short/integer/long to double
                        this.value = ((Number) inputValue).doubleValue();
                        this.valueType = valueTypeHint;
                        this.isDecimal = true;

                    } else if (inputValue instanceof Float) {
                        this.value = inputValue;
                        this.valueType = XSD_FLOAT;
                        this.isDecimal = true;

                    } else if (inputValue instanceof BigDecimal) {
                        BigDecimal bd = (BigDecimal) inputValue;
                        double dval = bd.doubleValue();
                        // make with same scale as Double
                        try {
                            BigDecimal bd2 =
                                Util.makeBigDecimalFromDouble(dval);
                            // Can it be a double
                            // Must use compareTo - see BigDecimal.equals
                            if (bd.compareTo(bd2) == 0) {
                                this.valueType = XSD_DOUBLE;
                                this.value = dval;
                            } else {
                                this.valueType = XSD_DECIMAL;
                                this.value = inputValue;
                            }
                        } catch (NumberFormatException ex) {
                            this.valueType = XSD_DECIMAL;
                            this.value = inputValue;
                        }
                        this.isDecimal = true;

                    } else if (inputValue instanceof BigInteger) {
                        // What should be done here? Convert ot BigDecimal
                        // and see if it can be a double or not?
                        // See if there is loss of precision in the convertion?
                        // Don't know. For now, just keep it a integral
                        // value.
                        BigInteger bi = (BigInteger) inputValue;
                        // See if it can be an integer or long
                        long lval = bi.longValue();
                        if (bi.equals(BigInteger.valueOf(lval))) {
                            // It can be converted from BigInteger to long
                            // without loss of precision.
                            setValueAndType(lval);
                        } else {
                            // It can not be converted to a long.
                            this.valueType = XSD_INTEGER;
                            this.value = inputValue;
                            this.isDecimal = true;
                        }

                    } else if (inputValue instanceof Number) {
                        // Don't know what Number type we have here.
                        // Note: this could result in precision loss.
                        this.value = ((Number) inputValue).doubleValue();
                        this.valueType = valueTypeHint;
                        this.isDecimal = true;

                    } else {
                        // Who knows what we are dealing with,
                        // hope for the best?!?
                        this.valueType = valueTypeHint;
                        this.value = inputValue;
                        this.isDecimal = true;
                    }
                }
            } else {
                // There is no valueType "hint", so just get it from the value.
                if (inputValue instanceof String) {
                    this.valueType = XSD_STRING;
                    this.value = inputValue;
                    this.isDecimal = false;

                } else if (inputValue instanceof Integer) {
                    this.valueType = XSD_INT;
                    this.value = inputValue;
                    this.isDecimal = false;

                } else if (inputValue instanceof Byte) {
                    Byte b = (Byte) inputValue;
                    this.valueType = XSD_BYTE;
                    this.value = b.intValue();
                    this.isDecimal = false;

                } else if (inputValue instanceof Short) {
                    Short s = (Short) inputValue;
                    this.valueType = XSD_SHORT;
                    this.value = s.intValue();
                    this.isDecimal = false;

                } else if (inputValue instanceof Long) {
                    // See if it can be an integer or long
                    setValueAndType((Long) inputValue);

                } else if (inputValue instanceof BigInteger) {
                    BigInteger bi = (BigInteger) inputValue;
                    // See if it can be an integer or long
                    long lval = bi.longValue();
                    if (bi.equals(BigInteger.valueOf(lval))) {
                        // It can be converted from BigInteger to long
                        // without loss of precision.
                        setValueAndType(lval);
                    } else {
                        // It can not be converted to a long.
                        this.valueType = XSD_INTEGER;
                        this.value = inputValue;
                        this.isDecimal = false;
                    }

                } else if (inputValue instanceof Float) {
                    this.valueType = XSD_FLOAT;
                    this.value = inputValue;
                    this.isDecimal = true;

                } else if (inputValue instanceof Double) {
                    this.valueType = XSD_DOUBLE;
                    this.value = inputValue;
                    this.isDecimal = true;

                } else if (inputValue instanceof BigDecimal) {
                    // See if it can be a double
                    BigDecimal bd = (BigDecimal) inputValue;
                    double dval = bd.doubleValue();
                    // make with same scale as Double
                    try {
                        BigDecimal bd2 =
                                Util.makeBigDecimalFromDouble(dval);
                        // Can it be a double
                        // Must use compareTo - see BigDecimal.equals
                        if (bd.compareTo(bd2) == 0) {
                            this.valueType = XSD_DOUBLE;
                            this.value = dval;
                        } else {
                            this.valueType = XSD_DECIMAL;
                            this.value = inputValue;
                        }
                    } catch (NumberFormatException ex) {
                        this.valueType = XSD_DECIMAL;
                        this.value = inputValue;
                    }
                    this.isDecimal = true;

                } else if (inputValue instanceof Number) {
                    // Don't know what Number type we have here.
                    // Note: this could result in precision loss.
                    this.value = ((Number) inputValue).longValue();
                    this.valueType = XSD_LONG;
                    this.isDecimal = false;

                } else if (inputValue instanceof Boolean) {
                    this.value = inputValue;
                    this.valueType = XSD_BOOLEAN;
                    this.isDecimal = false;
                } else {
                    // Who knows what we are dealing with,
                    // hope for the best?!?
                    this.valueType = XSD_STRING;
                    this.value = inputValue;
                    this.isDecimal = false;
                }
            }

            // CellOrdinal should be int
            // There is a conflict
            // This is fix for Power BI - does not support xsd:int
            // We can try to XSD_INTEGER
            if(this.valueType != null && this.valueType.equals(XSD_INT)) {
                this.valueType = XSD_INTEGER;
            }
        }
        private void setValueAndType(long lval) {
            if (! isValidXsdInt(lval)) {
                // No, it can not be a integer, must be a long
                this.valueType = XSD_LONG;
                this.value = lval;
            } else {
                // Its an integer.
                this.valueType = XSD_INT;
                this.value = (int) lval;
            }
            this.isDecimal = false;
        }
    }



    /**
     * The xsi:type of a cell value in a multidimensional (MDX) ExecuteResponse. ValueInfo writes
     * every int32 as xsd:integer, a Power BI workaround; Excel's OLAP slicer cannot read that
     * type: it counts the level's members with a calculated member and never gets the count, so
     * Slicers.Add fails with E_UNEXPECTED. Analysis Services answers xsd:int, so an MDX reply
     * does too. DAX replies are tabular and keep ValueInfo's type.
     */
    public static String multidimensionalValueType(Object value) {
        return multidimensionalValueType(new ValueInfo(null, value));
    }

    private static String multidimensionalValueType(ValueInfo vi) {
        if (XSD_INTEGER.equals(vi.valueType) && vi.value instanceof Integer) {
            return XSD_INT;
        }
        return vi.valueType;
    }

    /** The xsi:type ValueInfo gives a value with no data type, as a tabular (DAX) reply has it. */
    public static String tabularValueType(Object value) {
        return new ValueInfo(null, value).valueType;
    }

    private static String computeXsd(SetType setType) {
        final StringWriter sw = new StringWriter();
        SaxWriter writer = new DefaultSaxWriter(new PrintWriter(sw), 3);
        writeDatasetXmlSchema(writer, setType);
        writer.flush();
        return sw.toString();
    }

    private static String computeEmptyXsd(SetType setType) {
        final StringWriter sw = new StringWriter();
        SaxWriter writer = new DefaultSaxWriter(new PrintWriter(sw), 3);
        writeEmptyDatasetXmlSchema(writer, setType);
        writer.flush();
        return sw.toString();
    }

    private static interface QueryResult {
        void unparse(SaxWriter res) throws SAXException, OlapException, SQLException;
        void close() throws SQLException;
        void metadata(SaxWriter writer);
    }

    /**
     * Creates an <code>XmlaHandler</code>.
     *
     * <p>The connection factory may be null, as long as you override
     * {@link #getConnection(String, String, String, Properties)}.
     *
     * @param connectionFactory Connection factory
     * @param prefix XML Namespace. Typical value is "xmla", but a value of
     *   "cxmla" works around an Internet Explorer 7 bug
     */
    public XmlaHandler(ConnectionFactory connectionFactory, String prefix)
    {
        assert prefix != null;
        this.connectionFactory = connectionFactory;
        this.prefix = prefix;
    }

    /**
     * Processes a request.
     *
     * @param request  XML request, for example, "<SOAP-ENV:Envelope ...>".
     * @param response Destination for response
     * @throws XmlaException on error
     */
    /**
     * An Execute inside its trace's root span (mondrian.trace.Tracing). Discover requests are
     * not traced: Power BI and Excel send many per query and they run no MDX or SQL.
     */
    private void executeTraced(XmlaRequest request, XmlaResponse response)
        throws XmlaException
    {
        if (request.getProperties() != null) {
            mondrian.server.ClientRequest.application(
                request.getProperties().get("SspropInitAppName"));
        }
        mondrian.trace.Tracing.SpanHandle span =
            mondrian.trace.Tracing.start("xmla.execute", true, true);
        if (!span.isRecording()) {
            span.end();
            execute(request, response);
            return;
        }
        try {
            String statement = request.getStatement();
            span.set("rpc.system", "xmla")
                .set("session.id", request.getSessionId())
                .set("enduser.id", request.getUsername())
                .set("query.language", mondrian.trace.Tracing.language(statement))
                .text("db.query.text", statement);
            Map<String, String> props = request.getProperties();
            if (props != null) {
                span.set("emondrian.catalog", props.get("Catalog"))
                    .set("emondrian.cube", props.get("Cube"));
            }
            String[] origin = mondrian.trace.ClientAddress.origin();
            if (origin != null) {
                span.set("client.address", origin[0])
                    .set("user_agent.original", origin[1]);
            }
            execute(request, response);
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }

    public void process(XmlaRequest request, XmlaResponse response)
        throws XmlaException
    {
        Method method = request.getMethod();
        long start = System.currentTimeMillis();

        switch (method) {
        case DISCOVER:
            discover(request, response);
            break;
        case EXECUTE:
            executeTraced(request, response);
            break;
        default:
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_BAD_METHOD_CODE,
                HSB_BAD_METHOD_FAULT_FS,
                new IllegalArgumentException(
                    "Unsupported XML/A method: " + method));
        }
        if (LOGGER.isDebugEnabled()) {
            long end = System.currentTimeMillis();
            LOGGER.debug("XmlaHandler.process: time = " + (end - start));
            LOGGER.debug("XmlaHandler.process: " + Util.printMemory());
        }
    }

    private void checkFormat(XmlaRequest request) throws XmlaException {
        // Check response's rowset format in request
        final Map<String, String> properties = request.getProperties();
        if (request.isDrillThrough()) {
            Format format = getFormat(request, null);
            if (format != Format.Tabular) {
                throw new XmlaException(
                    CLIENT_FAULT_FC,
                    HSB_DRILL_THROUGH_FORMAT_CODE,
                    HSB_DRILL_THROUGH_FORMAT_FAULT_FS,
                    new UnsupportedOperationException(
                        "<Format>: only 'Tabular' allowed when drilling "
                        + "through"));
            }
        } else {
            final String formatName =
                properties.get(PropertyDefinition.Format.name());
            if (formatName != null) {
                Format format = getFormat(request, null);
                if (format != Format.Multidimensional
                    && format != Format.Tabular
                    && format != Format.Native)
                {
                    //Galaktika: Support for Native format
                    throw new UnsupportedOperationException(
                        "<Format>: only 'Multidimensional', 'Tabular' and 'Native' "
                        + "currently supported");
                }
            }
            final String axisFormatName =
                properties.get(PropertyDefinition.AxisFormat.name());
            if (axisFormatName != null) {
                AxisFormat axisFormat = Util.lookup(
                    AxisFormat.class, axisFormatName, null);

                if (axisFormat != AxisFormat.TupleFormat) {
                    throw new UnsupportedOperationException(
                        "<AxisFormat>: only 'TupleFormat' currently supported");
                }
            }
        }
    }

    /**
     * Requests in progress, for CANCEL to mark. Every Execute adds and removes
     * itself while a CANCEL iterates, concurrently: a plain ArrayList threw
     * ConcurrentModificationException under Power BI's parallel queries.
     */
    private final List<XmlaRequest> currentRequests =
        new java.util.concurrent.CopyOnWriteArrayList<XmlaRequest>();

    /**
     * The cause of the fault a request canceled by an XML/A {@code Cancel} answers with.
     * {@code XmlaServlet} logs it as one INFO line: a client canceling is routine (ADOMD.NET
     * cancels every result it closes before reading it all, so Power Query's previews end in one).
     */
    public static final class CanceledByClientException extends Exception {
        public CanceledByClientException() {
            super("The query was canceled by user.");
        }
    }

    private static void closeQuietly(java.sql.Statement statement) {
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException e) {
                // ignore
            }
        }
    }

    private void checkedCanceled(XmlaRequest request) {
        String canceled = request.getProperties().get("CANCELED");
        if(canceled != null && canceled.equals("true")) {
            throw new XmlaException(
                    CLIENT_FAULT_FC,
                    "3238658121",
                    "",
                    new CanceledByClientException()
            );
        }
    }

    /**
     * Marks the requests running in a session as canceled, except the Cancel request itself: it is
     * in {@link #currentRequests} too, with the same session, and marking it made every Cancel
     * answer with "The query was canceled by user." although it had done its job.
     */
    private void markCanceled(XmlaRequest cancelRequest, String sessionId) {
        if (sessionId == null) {
            return;
        }
        for (XmlaRequest xmlaRequest : currentRequests) {
            if (xmlaRequest != cancelRequest && sessionId.equals(xmlaRequest.getSessionId())) {
                ((mondrian.xmla.impl.DefaultXmlaRequest) xmlaRequest).setProperty("CANCELED", "true");
            }
        }
    }

    private void resetSharedSession(XmlaRequest request, String catalogName) {
        checkServerPermission(request, ServerPermissions.Capability.CACHE_RESET);
        if (connectionFactory instanceof mondrian.olap.MondrianServer) {
            final mondrian.server.Repository repository =
                ((mondrian.olap.MondrianServer) connectionFactory).getRepository();
            if (repository instanceof FileRepository) {
                ((FileRepository) repository).resetSharedSession(catalogName);
                return;
            }
        }
        throw Util.newError("This server has no datasources.xml");
    }

    private void execute(
        XmlaRequest request,
        XmlaResponse response)
        throws XmlaException
    {
        mondrian.xmla.impl.DefaultXmlaRequest defaultXmlaRequest = (mondrian.xmla.impl.DefaultXmlaRequest)request;

        currentRequests.add(request);

        final Map<String, String> properties = request.getProperties();

        // Default responseMimeType is SOAP.
        Enumeration.ResponseMimeType responseMimeType =
                getResponseMimeType(request);

        // Default value is SchemaData, or Data for JSON responses.
        final String contentName =
                properties.get(PropertyDefinition.Content.name());
        Content content = Util.lookup(
                Content.class,
                contentName,
                responseMimeType == Enumeration.ResponseMimeType.JSON
                        ? Content.Data
                        : Content.DEFAULT);

        // Handle execute
        QueryResult result = null;

        // Connections this method opens for itself (to parse the statement, to find
        // the session to cancel, to reach the repository or the schema), closed in
        // the finally below. They used to be left open: the server's connection map
        // holds them weakly, so they lingered until a full GC and every Execute
        // added one to emondrian_connections.
        final List<OlapConnection> ownConnections = new ArrayList<OlapConnection>();

        try {

            if(defaultXmlaRequest.getCommand().toUpperCase().equals("CANCEL")){
                try {
                    final OlapConnection connection1 = getConnection(request, Collections.<String, String>emptyMap());
                    ownConnections.add(connection1);
                    final mondrian.rolap.RolapConnection rolapConnection1 =
                            ((mondrian.olap4j.MondrianOlap4jConnection) connection1).getMondrianConnection();

                    markCanceled(request, rolapConnection1.getConnectInfo().get("sessionId"));

                    mondrian.olap.MondrianServer mondrianServer =
                            mondrian.olap.MondrianServer.forConnection(rolapConnection1);
                    String sessionId = rolapConnection1.getConnectInfo().get("sessionId");
                    for(mondrian.server.Statement statement: mondrianServer.getStatements(sessionId)) {
                        if(sessionId != null && sessionId.equals(statement.getMondrianConnection().getConnectInfo().get("sessionId"))){
                            statement.cancel();
                        }
                    }
                    markCanceled(request, sessionId);
                } catch (org.olap4j.OlapException oe) {
                    throw new XmlaException(
                            CLIENT_FAULT_FC,
                            "3238658121",
                            USM_DOM_PARSE_FAULT_FS,
                            oe);
                } catch (java.sql.SQLException oe) {
                    throw new XmlaException(
                            CLIENT_FAULT_FC,
                            "3238658121",
                            USM_DOM_PARSE_FAULT_FS,
                            oe);
                }
            }
            else if(defaultXmlaRequest.getCommand().toUpperCase().equals("ALTER")) {
                boolean validate =  "true".equals(defaultXmlaRequest.getProperties().get("Validate"));
                boolean alterDatabase = "Database".equals(defaultXmlaRequest.getProperties().get("ObjectType"));
                boolean alterSchema = "Schema".equals(defaultXmlaRequest.getProperties().get("ObjectType"));

                if(alterDatabase) {
                    checkServerPermission(
                            request,
                            ServerPermissions.Capability.DATABASE_MANAGE);
                    final OlapConnection connection1 = getConnection(request, Collections.<String, String>emptyMap());
                    ownConnections.add(connection1);
                    final mondrian.rolap.RolapConnection rolapConnection1 =
                            ((mondrian.olap4j.MondrianOlap4jConnection) connection1).getMondrianConnection();
                    final mondrian.olap.MondrianServer mondrianServer =
                            mondrian.olap.MondrianServer.forConnection(rolapConnection1);
                    final mondrian.server.Repository repository = mondrianServer.getRepository();
                    if(repository instanceof FileRepository) {
                        mondrian.server.FileRepository fileRepository = (FileRepository)repository;
                        final String objectDefinition = ((mondrian.xmla.impl.DefaultXmlaRequest) request).getObjectDefinition();
                        fileRepository.setContent(objectDefinition);
                    }
                }
                else if(alterSchema) {
                    final ServerObject serverObject = ((mondrian.xmla.impl.DefaultXmlaRequest) request).getServerObject();
                    if (serverObject != null) {
                        final OlapConnection connection1 = getConnection(null, serverObject.getDatabaseID(), null);
                        ownConnections.add(connection1);

                        try {

                            final mondrian.rolap.RolapConnection rolapConnection1 =
                                    ((mondrian.olap4j.MondrianOlap4jConnection) connection1).getMondrianConnection();
                            final String catalogUrl = rolapConnection1.getCatalogUrl();
                            final String objectDefinition = ((mondrian.xmla.impl.DefaultXmlaRequest) request).getObjectDefinition();

                            //Try to create a schema to check xml.
                            mondrian.rolap.RolapSchema prevSchema = rolapConnection1.getSchema();

                            // Validating parses the candidate XML and reports on
                            // it without touching the live file; only the branch
                            // below actually rewrites the schema.
                            checkServerPermission(
                                    prevSchema,
                                    request,
                                    validate
                                            ? ServerPermissions.Capability.SCHEMA_READ
                                            : ServerPermissions.Capability.SCHEMA_WRITE);

                            if (validate) {
//                        if (true) {
                                List<Column> columns = new ArrayList<>();
                                columns.add(
                                        new Column("Text", Types.VARCHAR, 0)
                                );
                                List<Object[]> rows = new ArrayList<Object[]>();

                                try {
                                    mondrian.rolap.RolapSchema rolapSchema = new mondrian.rolap.RolapSchema(
                                            prevSchema.getKey(),
                                            null,
                                            catalogUrl,
                                            objectDefinition,
                                            rolapConnection1.getConnectInfo(),
                                            null
                                    );
                                } catch (RuntimeException e) {
                                    rows.add(new Object[]{e.getMessage()});
                                }

                                result = new TabularRowSet(columns, rows);
                            } else {
                                mondrian.rolap.RolapSchema rolapSchema = new mondrian.rolap.RolapSchema(
                                        prevSchema.getKey(),
                                        null,
                                        catalogUrl,
                                        objectDefinition,
                                        rolapConnection1.getConnectInfo(),
                                        null
                                );

                                String filePath = java.net.URI.create(catalogUrl).getPath();
                                java.io.BufferedWriter out = new java.io.BufferedWriter(new java.io.FileWriter(filePath));
                                try {
                                    out.write(objectDefinition);
                                } finally {
                                    out.close();
                                }
                                if (rolapConnection1.isSharedSession()) {
                                    // Nobody would get the saved schema otherwise: there
                                    // is no new session of its own to load it.
                                    mondrian.rolap.RolapSchemaPool.instance().resetShared(
                                        rolapConnection1.getConnectInfo());
                                }
                            }
                        } catch (org.olap4j.OlapException oe) {
                            throw new XmlaException(
                                    CLIENT_FAULT_FC,
                                    "3238658121",
                                    USM_DOM_PARSE_FAULT_FS,
                                    oe);
                        } catch (java.io.IOException e) {
                            throw new XmlaException(
                                    CLIENT_FAULT_FC,
                                    "3238658121",
                                    USM_DOM_PARSE_FAULT_FS,
                                    e);
                        }

                    }
                }
            }
            else if(defaultXmlaRequest.getCommand().toUpperCase().equals("CLEARCACHE")) {
                // <ClearCache><Object><DatabaseID>catalog</DatabaseID></Object></ClearCache>, as
                // Analysis Services has it: resets the common session of a catalog declared
                // sharedSession="true" (engine .133). Sessions of their own are not touched.
                final ServerObject serverObject = defaultXmlaRequest.getServerObject();
                final String catalogName =
                    serverObject == null ? null : serverObject.getDatabaseID();
                if (catalogName == null || catalogName.trim().isEmpty()) {
                    throw Util.newError(
                        "ClearCache needs the catalog: <Object><DatabaseID>...</DatabaseID></Object>");
                }
                resetSharedSession(request, catalogName.trim());
            }
            else if(defaultXmlaRequest.getCommand().toUpperCase().equals("STATEMENT")
                && (request.getStatement() == null || request.getStatement().trim().isEmpty())
                && request.getProperties().get(PropertyDefinition.Catalog.name()) == null) {
                // An empty statement naming no catalog (Power BI opens each new session
                // with one) answers an empty result and needs no connection. Opening one
                // built the first catalog's schema for every new session, whatever
                // catalog the client then used.
            }
            else if(defaultXmlaRequest.getCommand().toUpperCase().equals("STATEMENT")) {
                final OlapConnection connection = getConnection(request, Collections.<String, String>emptyMap());
                ownConnections.add(connection);
                mondrian.rolap.RolapConnection rolapConnection =
                        ((mondrian.olap4j.MondrianOlap4jConnection) connection).getMondrianConnection();
                final String mdx = request.getStatement();
                // A DAX query of several EVALUATEs is answered one EVALUATE at a time, one result
                // each (engine .129): Power BI's batched matrix query sends two.
                final List<String> daxStatements =
                    mdx != null && XmlaUtil.isDaxQuery(mdx)
                        ? XmlaUtil.DaxParserImpl_splitQuery(mdx)
                        : null;
                QueryPart queryPart = null;
                // Parsed once (engine .129): a query comes back prepared on this connection and
                // is executed from it below; it used to be parsed here only to tell its kind and
                // then parsed again to execute it.
                final PreparedOlapStatement[] prepared = new PreparedOlapStatement[1];
                if(mdx != null && !mdx.isEmpty()
                    && (daxStatements == null || daxStatements.size() == 1)) {
                    queryPart = ((mondrian.olap4j.MondrianOlap4jConnection) connection)
                        .parseStatement(mdx, prepared);
                }

                if (daxStatements != null && daxStatements.size() > 1) {
                    checkedCanceled(request);
                    final List<QueryResult> results = new ArrayList<QueryResult>();
                    result = new MultipleResults(results);
                    for (String daxStatement : daxStatements) {
                        results.add(executeQuery(request, daxStatement));
                    }
                } else if (queryPart instanceof DrillThrough) {
                    result = executeDrillThroughQuery(request);
                } else if (queryPart instanceof CalculatedFormula) {
                    CalculatedFormula calculatedFormula = (CalculatedFormula)queryPart;
                    Formula formula = calculatedFormula.getFormula();
                    if (rolapConnection.isSharedSession()) {
                        // From here on this session has a copy of the catalog of its own.
                        final String catalogName =
                            request.getProperties().get(PropertyDefinition.Catalog.name());
                        final Session session = Session.getWithoutCheck(request.getSessionId());
                        if (session == null || catalogName == null) {
                            throw Util.newError(
                                "Creating a member or a set in a catalog with a shared session"
                                + " needs a session and the Catalog property");
                        }
                        session.useOwnCopy(catalogName);
                        final OlapConnection own =
                            getConnection(request, Collections.<String, String>emptyMap());
                        ownConnections.add(own);
                        rolapConnection =
                            ((mondrian.olap4j.MondrianOlap4jConnection) own).getMondrianConnection();
                    }
                    final mondrian.rolap.RolapSchema schema = rolapConnection.getSchema();
                    final mondrian.rolap.RolapCube cube = (mondrian.rolap.RolapCube)
                            schema.lookupCube(calculatedFormula.getCubeName(), false);
                    // Engine .123: the cube and the formula under the caller's role, never root.
                    if (cube == null
                        || rolapConnection.getRole().getAccess(cube) == mondrian.olap.Access.NONE)
                    {
                        throw mondrian.resource.MondrianResource.instance().MdxCubeNotFound.ex(
                            calculatedFormula.getCubeName());
                    }
                    if(formula.isMember()){
                        cube.createCalculatedMember(formula, rolapConnection.createRoleStatement());
                    }
                    else {
                        cube.createNamedSet(formula, rolapConnection.createRoleStatement());
                    }
                } else if (queryPart instanceof DmvQuery) {
                    DmvQuery dmvQuery = (DmvQuery)queryPart;

                    HashMap<String, String> upperCaseProperties = new HashMap<String, String>();
                    for (String key : request.getProperties().keySet()) {
                        String newKey = null;
                        if(key != null) {
                            newKey = key.toUpperCase();
                        }
                        upperCaseProperties.put(newKey, request.getProperties().get(key));
                    }

                    HashMap<String, Object> restrictions = new HashMap<String, Object>();
                    if(upperCaseProperties.containsKey(PropertyDefinition.Catalog.name().toUpperCase())) {
                        List<String> restriction = new ArrayList<String>();
                        restriction.add(request.getProperties().get("Catalog"));
                        restrictions.put(
                                Property.StandardMemberProperty.CATALOG_NAME.name(),
                                restriction);
                    }
                    mondrian.xmla.impl.DmvXmlaRequest dmvXmlaRequest = new mondrian.xmla.impl.DmvXmlaRequest(
                            restrictions,
                            request.getProperties(),
                            request.getRoleName(),
                            dmvQuery.getTableName().toUpperCase(),
                            request.getUsername(),
                            request.getPassword(),
                            request.getSessionId()
                    );

                    executeDmvQuery(
                            dmvXmlaRequest,
                            response,
                            dmvQuery.getTableName().toUpperCase(),
                            dmvQuery.getColumns(),
                            dmvQuery.getWhereExpression(),
                            defaultXmlaRequest.getParameters()
                    );

                    return;
                } else if (queryPart instanceof Refresh) {
                    Refresh refresh = (Refresh)queryPart;
                    if (rolapConnection.isSharedSession()) {
                        // Everybody's cache: the whole of it is reset, by who may do that.
                        checkServerPermission(
                            request,
                            ServerPermissions.Capability.CACHE_RESET);
                        rolapConnection.getSchema().lookupCube(refresh.getCubeName(), true);
                        mondrian.rolap.RolapSchemaPool.instance().resetShared(
                            rolapConnection.getConnectInfo());
                    } else {
                    final mondrian.rolap.RolapSchema schema = rolapConnection.getSchema();
                    final mondrian.rolap.RolapCube cube = (mondrian.rolap.RolapCube)
                            schema.lookupCube(refresh.getCubeName(), true);
                    cube.flushCache(rolapConnection);
                    }
                } else if (queryPart instanceof Update) {
                    // Writeback lives in the emondrian writeback module, loaded from /modules -
                    // it is licence-gated and under active development there. See
                    // emondrian-modules' context/writeback.md.
                    XmlaUtil.Writeback_executeUpdate(connection, (Update) queryPart);
                } else if (queryPart instanceof TransactionCommand) {
                    XmlaUtil.Writeback_executeTransactionCommand(
                            connection,
                            (TransactionCommand) queryPart,
                            request.getSessionId());
                } else {
                    // A query: executed from the statement prepared above. Before .129 the
                    // parse above was never closed either, and left one statement (with its
                    // query and connection) in the server's statement map per Execute until the
                    // XML/A session ended.
                    try {
                        checkedCanceled(request);
                    } catch (RuntimeException e) {
                        closeQuietly(prepared[0]);
                        throw e;
                    }
                    result = prepared[0] != null
                        ? executeQuery(request, mdx, connection, prepared[0])
                        : executeQuery(request);
                }
            }


            checkedCanceled(request);

            SaxWriter writer = response.getWriter();
            writer.startDocument();

            writer.startElement(
                    "ExecuteResponse",
                    "xmlns", NS_XMLA);
            writer.startElement("return");
            boolean rowset =
                    XmlaUtil.isDaxQuery(request.getStatement()) ||
                    request.isDrillThrough()
                            || Format.Tabular.name().equals(
                            request.getProperties().get(
                                    PropertyDefinition.Format.name()));
            if (result instanceof MultipleResults) {
                writeMultipleResults(writer, (MultipleResults) result, content);
                writer.endElement(); // return
                writer.endElement(); // ExecuteResponse
                checkedCanceled(request);
                writer.endDocument();
                return;
            }
            writer.startElement(
                    "root",
                    "xmlns",
                    result == null
                            ? NS_XMLA_EMPTY
                            : rowset
                            ? NS_XMLA_ROWSET
                            : NS_XMLA_MDDATASET,
                    "xmlns:xsi", NS_XSI,
                    "xmlns:xsd", NS_XSD,
                    "xmlns:EX", NS_XMLA_EX);

            switch (content) {
                case Schema:
                case SchemaData:
                    if (result != null) {
                        result.metadata(writer);
                    }
                /*
                //Galaktika: Do not write schema for NS_XMLA_EMPTY
                else {
                    if (rowset) {
                        writer.verbatim(EMPTY_ROW_SET_XML_SCHEMA);
                    } else {
                        writer.verbatim(EMPTY_MD_DATA_SET_XML_SCHEMA);
                    }
                }
                */
                    break;
            }

            try {
                switch (content) {
                    case Data:
                    case SchemaData:
                    case DataOmitDefaultSlicer:
                    case DataIncludeDefaultSlicer:
                        if (result != null) {
                            result.unparse(writer);
                        }
                        break;
                }
            } catch (XmlaException xex) {
                throw xex;
            } catch (Throwable t) {
                throw new XmlaException(
                        SERVER_FAULT_FC,
                        HSB_EXECUTE_UNPARSE_CODE,
                        HSB_EXECUTE_UNPARSE_FAULT_FS,
                        t);
            } finally {
                writer.endElement(); // root
                writer.endElement(); // return
                writer.endElement(); // ExecuteResponse
            }
            checkedCanceled(request);
            writer.endDocument();
        } catch (org.olap4j.OlapException oe) {
            throw new XmlaException(
                    CLIENT_FAULT_FC,
                    "3238658121",
                    USM_DOM_PARSE_FAULT_FS,
                    oe);
        } finally {
            currentRequests.remove(request);
            if (result != null) {
                try {
                    result.close();
                } catch (SQLException e) {
                    // ignore
                }
            }
            for (OlapConnection ownConnection : ownConnections) {
                try {
                    ownConnection.close();
                } catch (SQLException e) {
                    // ignore
                }
            }
        }
    }

    /**
     * Computes the XML Schema for a dataset.
     *
     * @param writer SAX writer
     * @param settype rowset or dataset?
     * @see RowsetDefinition#writeRowsetXmlSchema(SaxWriter)
     */
    static void writeDatasetXmlSchema(SaxWriter writer, SetType settype) {
        String setNsXmla =
            (settype == SetType.ROW_SET)
            ? NS_XMLA_ROWSET
            : NS_XMLA_MDDATASET;

        writer.startElement(
            "xsd:schema",
            "xmlns:xsd", NS_XSD,
            "targetNamespace", setNsXmla,
            "xmlns", setNsXmla,
            "xmlns:xsi", NS_XSI,
            "xmlns:sql", NS_XML_SQL,
            "elementFormDefault", "qualified");

        // MemberType

        writer.startElement(
            "xsd:complexType",
            "name", "MemberType");
        writer.startElement("xsd:sequence");
        writer.element(
            "xsd:element",
            "name", "UName",
            "type", XSD_STRING);
        writer.element(
            "xsd:element",
            "name", "Caption",
            "type", XSD_STRING);
        writer.element(
            "xsd:element",
            "name", "LName",
            "type", XSD_STRING);
        writer.element(
            "xsd:element",
            "name", "LNum",
            "type", XSD_UNSIGNED_INT);
        writer.element(
            "xsd:element",
            "name", "DisplayInfo",
            "type", XSD_UNSIGNED_INT);
        writer.startElement(
            "xsd:sequence",
            "maxOccurs", "unbounded",
            "minOccurs", 0);
        writer.element(
            "xsd:any",
            "processContents", "lax",
            "maxOccurs", "unbounded");
        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:sequence
        writer.element(
            "xsd:attribute",
                "name", "Hierarchy",
                "type", XSD_STRING);
        writer.endElement(); // xsd:complexType name="MemberType"

        // PropType

        writer.startElement(
            "xsd:complexType",
            "name", "PropType");
        writer.element(
            "xsd:attribute",
            "name", "name",
            "type", XSD_STRING);
        writer.endElement(); // xsd:complexType name="PropType"

        // TupleType

        writer.startElement(
            "xsd:complexType",
            "name", "TupleType");
        writer.startElement(
            "xsd:sequence",
            "maxOccurs", "unbounded");
        writer.element(
            "xsd:element",
            "name", "Member",
            "type", "MemberType");
        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:complexType name="TupleType"

        // MembersType

        writer.startElement(
            "xsd:complexType",
            "name", "MembersType");
        writer.startElement(
            "xsd:sequence",
            "maxOccurs", "unbounded");
        writer.element(
            "xsd:element",
            "name", "Member",
            "type", "MemberType");
        writer.endElement(); // xsd:sequence
        writer.element(
            "xsd:attribute",
            "name", "Hierarchy",
            "type", XSD_STRING);
        writer.endElement(); // xsd:complexType

        // TuplesType

        writer.startElement(
            "xsd:complexType",
            "name", "TuplesType");
        writer.startElement(
            "xsd:sequence",
            "maxOccurs", "unbounded");
        writer.element(
            "xsd:element",
            "name", "Tuple",
            "type", "TupleType");
        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:complexType

        // CrossProductType

        writer.startElement(
            "xsd:complexType",
            "name", "CrossProductType");
        writer.startElement("xsd:sequence");
        writer.startElement(
            "xsd:choice",
            "minOccurs", 0,
            "maxOccurs", "unbounded");
        writer.element(
            "xsd:element",
            "name", "Members",
            "type", "MembersType");
        writer.element(
            "xsd:element",
            "name", "Tuples",
            "type", "TuplesType");
        writer.endElement(); // xsd:choice
        writer.endElement(); // xsd:sequence
        writer.element(
            "xsd:attribute",
            "name", "Size",
            "type", XSD_UNSIGNED_INT);
        writer.endElement(); // xsd:complexType

        // OlapInfo

        writer.startElement(
            "xsd:complexType",
            "name", "OlapInfo");
        writer.startElement("xsd:sequence");

        { // <CubeInfo>
            writer.startElement(
                "xsd:element",
                "name", "CubeInfo");
            writer.startElement("xsd:complexType");
            writer.startElement("xsd:sequence");

            { // <Cube>
                writer.startElement(
                    "xsd:element",
                    "name", "Cube",
                    "maxOccurs", "unbounded");
                writer.startElement("xsd:complexType");
                writer.startElement("xsd:sequence");

                writer.element(
                    "xsd:element",
                    "name", "CubeName",
                    "type", XSD_STRING);

                writer.endElement(); // xsd:sequence
                writer.endElement(); // xsd:complexType
                writer.endElement(); // xsd:element name=Cube
            }

            writer.endElement(); // xsd:sequence
            writer.endElement(); // xsd:complexType
            writer.endElement(); // xsd:element name=CubeInfo
        }

        { // <AxesInfo>
            writer.startElement(
                "xsd:element",
                "name", "AxesInfo");
            writer.startElement("xsd:complexType");
            writer.startElement("xsd:sequence");
            { // <AxisInfo>
                writer.startElement(
                    "xsd:element",
                    "name", "AxisInfo",
                    "maxOccurs", "unbounded");
                writer.startElement("xsd:complexType");
                writer.startElement("xsd:sequence");

                { // <HierarchyInfo>
                    writer.startElement(
                        "xsd:element",
                        "name", "HierarchyInfo",
                        "minOccurs", 0,
                        "maxOccurs", "unbounded");
                    writer.startElement("xsd:complexType");
                    writer.startElement("xsd:sequence");
                    writer.startElement(
                        "xsd:sequence",
                        "maxOccurs", "unbounded");
                    writer.element(
                        "xsd:element",
                        "name", "UName",
                        "type", "PropType");
                    writer.element(
                        "xsd:element",
                        "name", "Caption",
                        "type", "PropType");
                    writer.element(
                        "xsd:element",
                        "name", "LName",
                        "type", "PropType");
                    writer.element(
                        "xsd:element",
                        "name", "LNum",
                        "type", "PropType");
                    writer.element(
                        "xsd:element",
                        "name", "DisplayInfo",
                        "type", "PropType",
                        "minOccurs", 0,
                        "maxOccurs", "unbounded");
                    if (false)
                    writer.element(
                        "xsd:element",
                        "name", "PARENT_MEMBER_NAME",
                        "type", "PropType",
                        "minOccurs", 0,
                        "maxOccurs", "unbounded");
                    writer.endElement(); // xsd:sequence

                    // This is the Depth element for JPivot??
                    writer.startElement("xsd:sequence");
                    writer.element(
                        "xsd:any",
                        "processContents", "lax",
                        "minOccurs", 0,
                        "maxOccurs", "unbounded");
                    writer.endElement(); // xsd:sequence

                    writer.endElement(); // xsd:sequence
                    writer.element(
                        "xsd:attribute",
                        "name", "name",
                        "type", XSD_STRING,
                        "use", "required");
                    writer.endElement(); // xsd:complexType
                    writer.endElement(); // xsd:element name=HierarchyInfo
                }
                writer.endElement(); // xsd:sequence
                writer.element(
                    "xsd:attribute",
                    "name", "name",
                    "type", XSD_STRING);
                writer.endElement(); // xsd:complexType
                writer.endElement(); // xsd:element name=AxisInfo
            }
            writer.endElement(); // xsd:sequence
            writer.endElement(); // xsd:complexType
            writer.endElement(); // xsd:element name=AxesInfo
        }

        // CellInfo

        { // <CellInfo>
            writer.startElement(
                "xsd:element",
                "name", "CellInfo");
            writer.startElement("xsd:complexType");
            writer.startElement("xsd:sequence");
            writer.startElement(
                "xsd:sequence",
                "minOccurs", 0,
                "maxOccurs", "unbounded");
            writer.startElement("xsd:choice");
            writer.element(
                "xsd:element",
                "name", "Value",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "FmtValue",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "BackColor",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "ForeColor",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "FontName",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "FontSize",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "FontFlags",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "FormatString",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "NonEmptyBehavior",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "SolveOrder",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "Updateable",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "Visible",
                "type", "PropType");
            writer.element(
                "xsd:element",
                "name", "Expression",
                "type", "PropType");
            writer.endElement(); // xsd:choice
            writer.endElement(); // xsd:sequence
            writer.startElement(
                "xsd:sequence",
                "maxOccurs", "unbounded",
                "minOccurs", 0);
            writer.element(
                "xsd:any",
                "processContents", "lax",
                "maxOccurs", "unbounded");
            writer.endElement(); // xsd:sequence
            writer.endElement(); // xsd:sequence
            writer.endElement(); // xsd:complexType
            writer.endElement(); // xsd:element name=CellInfo
        }

        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:complexType

        // Axes

        writer.startElement(
            "xsd:complexType",
            "name", "Axes");
        writer.startElement(
            "xsd:sequence",
            "maxOccurs", "unbounded");
        { // <Axis>
            writer.startElement(
                "xsd:element",
                "name", "Axis");
            writer.startElement("xsd:complexType");
            writer.startElement(
                "xsd:choice",
                "minOccurs", 0,
                "maxOccurs", "unbounded");
            writer.element(
                "xsd:element",
                "name", "CrossProduct",
                "type", "CrossProductType");
            writer.element(
                "xsd:element",
                "name", "Tuples",
                "type", "TuplesType");
            writer.element(
                "xsd:element",
                "name", "Members",
                "type", "MembersType");
            writer.endElement(); // xsd:choice
            writer.element(
                "xsd:attribute",
                "name", "name",
                "type", XSD_STRING);
            writer.endElement(); // xsd:complexType
        }
        writer.endElement(); // xsd:element
        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:complexType

        // CellData

        writer.startElement(
            "xsd:complexType",
            "name", "CellData");
        writer.startElement("xsd:sequence");
        { // <Cell>
            writer.startElement(
                "xsd:element",
                "name", "Cell",
                "minOccurs", 0,
                "maxOccurs", "unbounded");
            writer.startElement("xsd:complexType");
            writer.startElement(
                "xsd:sequence",
                "maxOccurs", "unbounded");
            writer.startElement("xsd:choice");
            writer.element(
                "xsd:element",
                "name", "Value");
            writer.element(
                "xsd:element",
                "name", "FmtValue",
                "type", XSD_STRING);
            writer.element(
                "xsd:element",
                "name", "BackColor",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "ForeColor",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "FontName",
                "type", XSD_STRING);
            writer.element(
                "xsd:element",
                "name", "FontSize",
                "type", "xsd:unsignedShort");
            writer.element(
                "xsd:element",
                "name", "FontFlags",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "FormatString",
                "type", XSD_STRING);
            writer.element(
                "xsd:element",
                "name", "NonEmptyBehavior",
                "type", "xsd:unsignedShort");
            writer.element(
                "xsd:element",
                "name", "SolveOrder",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "Updateable",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "Visible",
                "type", XSD_UNSIGNED_INT);
            writer.element(
                "xsd:element",
                "name", "Expression",
                "type", XSD_STRING);
            writer.endElement(); // xsd:choice
            writer.endElement(); // xsd:sequence
            writer.element(
                "xsd:attribute",
                "name", "CellOrdinal",
                "type", XSD_UNSIGNED_INT,
                "use", "required");
            writer.endElement(); // xsd:complexType
            writer.endElement(); // xsd:element name=Cell
        }
        writer.endElement(); // xsd:sequence
        writer.endElement(); // xsd:complexType

        { // <root>
            writer.startElement(
                "xsd:element",
                "name", "root");
            writer.startElement("xsd:complexType");
            writer.startElement(
                "xsd:sequence",
                "maxOccurs", "unbounded");
            writer.element(
                "xsd:element",
                "name", "OlapInfo",
                "type", "OlapInfo");
            writer.element(
                "xsd:element",
                "name", "Axes",
                "type", "Axes");
            writer.element(
                "xsd:element",
                "name", "CellData",
                "type", "CellData");
            writer.endElement(); // xsd:sequence
            writer.endElement(); // xsd:complexType
            writer.endElement(); // xsd:element name=root
        }

        writer.endElement(); // xsd:schema
    }

    static void writeEmptyDatasetXmlSchema(SaxWriter writer, SetType setType) {
        String setNsXmla = NS_XMLA_ROWSET;
        writer.startElement(
            "xsd:schema",
            "xmlns:xsd", NS_XSD,
            "targetNamespace", setNsXmla,
            "xmlns", setNsXmla,
            "xmlns:xsi", NS_XSI,
            "xmlns:sql", NS_XML_SQL,
            "elementFormDefault", "qualified");

        writer.element(
            "xsd:element",
            "name", "root");

        writer.endElement(); // xsd:schema
    }

    private QueryResult executeDrillThroughQuery(XmlaRequest request)
        throws XmlaException
    {
        checkFormat(request);

        final Map<String, String> properties = request.getProperties();
        String tabFields =
            properties.get(PropertyDefinition.TableFields.name());
        if (tabFields != null && tabFields.length() == 0) {
            tabFields = null;
        }
        final String advancedFlag =
            properties.get(PropertyDefinition.AdvancedFlag.name());
        final boolean advanced = Boolean.parseBoolean(advancedFlag);
        final boolean enableRowCount =
            MondrianProperties.instance().EnableTotalCount.booleanValue();
        final int[] rowCountSlot = enableRowCount ? new int[]{0} : null;
        OlapConnection connection = null;
        OlapStatement statement = null;
        ResultSet resultSet = null;
        try {
            connection =
                getConnection(request, Collections.<String, String>emptyMap());
            statement = connection.createStatement();
            resultSet =
                getExtra(connection).executeDrillthrough(
                    statement,
                    request.getStatement(),
                    advanced,
                    tabFields,
                    rowCountSlot);
            int rowCount = enableRowCount ? rowCountSlot[0] : -1;
            RolapDrillThroughAction rolapDrillThroughAction =
                    SqlStatement.DrillThroughResults.get(resultSet.getStatement());
            TabularRowSet tabularRowSet = new TabularRowSet(resultSet, rowCount);
            if(rolapDrillThroughAction != null) {
                List<RolapDrillThroughColumn> rolapDrillThroughColumns = rolapDrillThroughAction.getColumns();
                for(int i = 0; i < rolapDrillThroughColumns.size(); i++) {
                    tabularRowSet.setColumnName(i, rolapDrillThroughColumns.get(i).getName());
                }
            }
            return tabularRowSet;
        } catch (XmlaException xex) {
            throw xex;
        } catch (SQLException sqle) {
            throw new XmlaException(
                SERVER_FAULT_FC,
                HSB_DRILL_THROUGH_SQL_CODE,
                HSB_DRILL_THROUGH_SQL_FAULT_FS,
                Util.newError(sqle, "Error in drill through"));
        } catch (RuntimeException e) {
            // NOTE: One important error is "cannot drill through on the cell"
            throw new XmlaException(
                SERVER_FAULT_FC,
                HSB_DRILL_THROUGH_SQL_CODE,
                HSB_DRILL_THROUGH_SQL_FAULT_FS,
                e);
        } finally {
            if (resultSet != null) {
                try {
                    resultSet.close();
                } catch (SQLException e) {
                    // ignore
                }
            }
            if (statement != null) {
                try {
                    statement.close();
                } catch (SQLException e) {
                    // ignore
                }
            }
            if (connection != null) {
                try {
                    connection.close();
                } catch (SQLException e) {
                    // ignore
                }
            }
        }
    }

    static class Column {
        private String name;
        private String encodedName;
        private final String xsdType;

        Column(String name, int type, int scale) {
            this.setName(name);

            this.xsdType = sqlToXsdType(type, scale);
        }

        public void setName(String name) {
            this.name = name;

            // replace invalid XML element name, like " ", with "_x0020_" in
            // column headers, otherwise will generate a badly-formatted xml
            // doc.
            this.encodedName =
                    XmlaUtil.ElementNameEncoder.INSTANCE.encode(name);
        }
    }

    static class TabularRowSet implements QueryResult {
        private List<Column> columns = new ArrayList<Column>();
        private List<Object[]> rows;
        private int totalCount;

        /**
         * Creates a TabularRowSet based upon a SQL statement result.
         *
         * <p>Does not close the ResultSet, on success or failure. Client
         * must do it.
         *
         * @param rs Result set
         * @param totalCount Total number of rows. If >= 0, writes the
         *   "totalCount" attribute into the XMLA response.
         *
         * @throws SQLException on error
         */
        public TabularRowSet(
            ResultSet rs,
            int totalCount)
            throws SQLException
        {
            this.totalCount = totalCount;
            ResultSetMetaData md = rs.getMetaData();
            int columnCount = md.getColumnCount();

            // populate column defs
            for (int i = 0; i < columnCount; i++) {
                columns.add(
                    new Column(
                        md.getColumnLabel(i + 1),
                        md.getColumnType(i + 1),
                        md.getScale(i + 1)));
            }

            // Populate data; assume that SqlStatement is already positioned
            // on first row (or isDone() is true), and assume that the
            // number of rows returned is limited.
            rows = new ArrayList<Object[]>();
            while (rs.next()) {
                Object[] row = new Object[columnCount];
                for (int i = 0; i < columnCount; i++) {
                    row[i] = rs.getObject(i + 1);
                }
                rows.add(row);
            }
        }

        /**
         * Alternate constructor for advanced drill-through.
         *
         * @param tableFieldMap Map from table name to a list of the names of
         *      the fields in the table
         * @param tableList List of table names
         */
        public TabularRowSet(
            Map<String, List<String>> tableFieldMap, List<String> tableList)
        {
            for (String tableName : tableList) {
                List<String> fieldNames = tableFieldMap.get(tableName);
                for (String fieldName : fieldNames) {
                    columns.add(
                        new Column(
                            tableName + "." + fieldName,
                            Types.VARCHAR, // don't know the real type
                            0));
                }
            }

            rows = new ArrayList<Object[]>();
            Object[] row = new Object[columns.size()];
            for (int k = 0; k < row.length; k++) {
                row[k] = k;
            }
            rows.add(row);
        }

        public TabularRowSet(
                List<Column> columns,
                List<Object[]> rows)
        {
            if(columns != null ){
               this.columns = columns;
            }
            if(rows != null) {
                this.rows = rows;
                this.totalCount = this.rows.size();
            }
        }

        public void close() {
            // no resources to close
        }

        public void unparse(SaxWriter writer) throws SAXException {
            // write total count row if enabled
            if (totalCount >= 0) {
                String countStr = Integer.toString(totalCount);
                writer.startElement("row");
                for (Column column : columns) {
                    writer.startElement(column.encodedName);
                    writer.characters(countStr);
                    writer.endElement();
                }
                writer.endElement(); // row
            }

            for (Object[] row : rows) {
                writer.startElement("row");
                for (int i = 0; i < row.length; i++) {
                    Object value = row[i];
                    if(value != null) {
                        writer.startElement(
                                columns.get(i).encodedName,
                                new Object[]{
                                        "xsi:type",
                                        columns.get(i).xsdType});
                        if (value == null) {
                            writer.characters("null");
                        } else {
                            // Excel crashes if there are more than 4 digits after point in BigDecimal
                            if(value instanceof java.math.BigDecimal) {
                                value = ((java.math.BigDecimal)value).setScale(4, java.math.RoundingMode.HALF_EVEN);
                            }
                            String valueString = value.toString();
                            if (value instanceof Number) {
                                valueString =
                                        XmlaUtil.normalizeNumericString(valueString);
                            }
                            writer.characters(valueString);
                        }
                        writer.endElement();
                    }
                }
                writer.endElement(); // row
            }
        }

        /**
         * Writes the tabular drillthrough schema
         *
         * @param writer Writer
         */
        public void metadata(SaxWriter writer) {
            writer.startElement(
                "xsd:schema",
                "xmlns:xsd", NS_XSD,
                "targetNamespace", NS_XMLA_ROWSET,
                "xmlns", NS_XMLA_ROWSET,
                "xmlns:xsi", NS_XSI,
                "xmlns:sql", NS_XML_SQL,
                "elementFormDefault", "qualified");

            { // <root>
                writer.startElement(
                    "xsd:element",
                    "name", "root");
                writer.startElement("xsd:complexType");
                writer.startElement("xsd:sequence");
                writer.element(
                    "xsd:element",
                    "maxOccurs", "unbounded",
                    "minOccurs", 0,
                    "name", "row",
                    "type", "row");
                writer.endElement(); // xsd:sequence
                writer.endElement(); // xsd:complexType
                writer.endElement(); // xsd:element name=root
            }

            { // xsd:simpleType name="uuid"
                writer.startElement(
                    "xsd:simpleType",
                        "name", "uuid");
                writer.startElement(
                    "xsd:restriction",
                    "base", XSD_STRING);
                writer.element(
                    "xsd:pattern",
                    "value", RowsetDefinition.UUID_PATTERN);
                writer.endElement(); // xsd:restriction
                writer.endElement(); // xsd:simpleType
            }

            { // xsd:complexType name="row"
                writer.startElement(
                    "xsd:complexType",
                    "name", "row");
                writer.startElement("xsd:sequence");
                for (Column column : columns) {
                    writer.element(
                        "xsd:element",
                        "minOccurs", 0,
                        "name", column.encodedName,
                        "sql:field", column.name,
                        "type", column.xsdType);
                }

                writer.endElement(); // xsd:sequence
                writer.endElement(); // xsd:complexType
            }
            writer.endElement(); // xsd:schema
        }

        public void setColumnName(int index, String name) {
            this.columns.get(index).setName(name);
        }
    }

    /**
     * Converts a SQL type to XSD type.
     *
     * @param sqlType SQL type
     * @return XSD type
     */
    private static String sqlToXsdType(final int sqlType, final int scale) {
        switch (sqlType) {
        // Integer
        case Types.INTEGER:
        case Types.SMALLINT:
        case Types.TINYINT:
            return XSD_INTEGER;
        case Types.NUMERIC:
        case Types.DECIMAL:
             // Oracle reports all numbers as NUMERIC. We check
             // the scale of the column and pick the right XSD type.
            if (scale == 0) {
                return XSD_INTEGER;
            } else {
                return XSD_DECIMAL;
            }
        case Types.BIGINT:
            return XSD_INTEGER;
        // Real
        case Types.DOUBLE:
        case Types.FLOAT:
            return XSD_DOUBLE;
            // Date and time
        case Types.TIME:
        case Types.TIMESTAMP:
        case Types.DATE:
            return XSD_STRING;
            // Other
        default:
            return XSD_STRING;
        }
    }

    /**
     * Results of several statements answered as one response, each in its own {@code root}
     * inside a {@code results} element: a DAX query of several EVALUATEs.
     */
    private static final class MultipleResults implements QueryResult {
        final List<QueryResult> results;

        MultipleResults(List<QueryResult> results) {
            this.results = results;
        }

        public void unparse(SaxWriter writer) {
            throw new UnsupportedOperationException("written by writeMultipleResults");
        }

        public void metadata(SaxWriter writer) {
            throw new UnsupportedOperationException("written by writeMultipleResults");
        }

        public void close() throws SQLException {
            SQLException first = null;
            for (QueryResult result : results) {
                try {
                    result.close();
                } catch (SQLException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }

    private static void writeMultipleResults(
        SaxWriter writer, MultipleResults multiple, Content content)
    {
        writer.startElement("results", "xmlns", NS_XMLA_MULTIPLE_RESULTS);
        try {
            for (QueryResult result : multiple.results) {
                writer.startElement(
                    "root",
                    "xmlns", NS_XMLA_ROWSET,
                    "xmlns:xsi", NS_XSI,
                    "xmlns:xsd", NS_XSD,
                    "xmlns:EX", NS_XMLA_EX);
                try {
                    switch (content) {
                    case Schema:
                    case SchemaData:
                        result.metadata(writer);
                        break;
                    }
                    switch (content) {
                    case Data:
                    case SchemaData:
                    case DataOmitDefaultSlicer:
                    case DataIncludeDefaultSlicer:
                        result.unparse(writer);
                        break;
                    }
                } catch (XmlaException xex) {
                    throw xex;
                } catch (Throwable t) {
                    throw new XmlaException(
                        SERVER_FAULT_FC,
                        HSB_EXECUTE_UNPARSE_CODE,
                        HSB_EXECUTE_UNPARSE_FAULT_FS,
                        t);
                } finally {
                    writer.endElement(); // root
                }
            }
        } finally {
            writer.endElement(); // results
        }
    }

    private QueryResult executeQuery(XmlaRequest request)
        throws XmlaException, OlapException
    {
        return executeQuery(request, request.getStatement());
    }

    private QueryResult executeQuery(XmlaRequest request, String mdx)
        throws XmlaException, OlapException
    {
        return executeQuery(request, mdx, null, null);
    }

    /**
     * Executes a query. With {@code preparedConnection} and {@code prepared} given (engine .129),
     * the query is the one already parsed on that connection to tell the statement's kind, and is
     * executed without parsing it again.
     */
    private QueryResult executeQuery(
        XmlaRequest request,
        String mdx,
        OlapConnection preparedConnection,
        PreparedOlapStatement prepared)
        throws XmlaException, OlapException
    {

        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("mdx: \"" + mdx + "\"");
        }

        if ((mdx == null) || (mdx.length() == 0)) {
            return null;
        }
        checkFormat(request);

        OlapConnection connection = null;
        PreparedOlapStatement statement = null;
        CellSet cellSet = null;
        boolean success = false;
        try {
            connection = preparedConnection != null
                ? preparedConnection
                : getConnection(request, Collections.<String, String>emptyMap());
            getExtra(connection).setPreferList(connection);
            try {
                statement = prepared != null
                    ? prepared
                    : connection.prepareOlapStatement(mdx);
            } catch (XmlaException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new XmlaException(
                    CLIENT_FAULT_FC,
                    HSB_PARSE_QUERY_CODE,
                    HSB_PARSE_QUERY_FAULT_FS,
                    ex);
            }
            try {
                cellSet = statement.executeQuery();

                final Format format = getFormat(request, Format.Native);
                final Content content = getContent(request);
                final Enumeration.ResponseMimeType responseMimeType =
                    getResponseMimeType(request);
                final MDDataSet dataSet;
                boolean rowset =
                        XmlaUtil.isDaxQuery(mdx) ||
                                Format.Tabular.name().equals(
                                request.getProperties().get(
                                        PropertyDefinition.Format.name()));
                if(rowset) {
                    dataSet =
                            new MDDataSet_Tabular(cellSet);
                }
                else {
                    dataSet =
                        new MDDataSet_Multidimensional(
                            cellSet,
                            connection,
                            content != Content.DataIncludeDefaultSlicer,
                            responseMimeType
                            == Enumeration.ResponseMimeType.JSON);
                }
                success = true;
                return dataSet;
            } catch (XmlaException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new XmlaException(
                    SERVER_FAULT_FC,
                    HSB_EXECUTE_QUERY_CODE,
                    HSB_EXECUTE_QUERY_FAULT_FS,
                    ex);
            }
        } finally {
            if (!success) {
                if (cellSet != null) {
                    try {
                        cellSet.close();
                    } catch (SQLException e) {
                        // ignore
                    }
                }
                if (statement != null) {
                    try {
                        statement.close();
                    } catch (SQLException e) {
                        // ignore
                    }
                }
                if (connection != null) {
                    try {
                        connection.close();
                    } catch (SQLException e) {
                        // ignore
                    }
                }
            }
        }
    }

    private static Format getFormat(
        XmlaRequest request,
        Format defaultValue)
    {
        final String formatName =
            request.getProperties().get(
                PropertyDefinition.Format.name());
        return Util.lookup(
            Format.class,
            formatName, defaultValue);
    }

    private static Content getContent(XmlaRequest request) {
        final String contentName =
            request.getProperties().get(
                PropertyDefinition.Content.name());
        return Util.lookup(
            Content.class,
            contentName,
            Content.DEFAULT);
    }

    private static Enumeration.ResponseMimeType getResponseMimeType(
        XmlaRequest request)
    {
        Enumeration.ResponseMimeType mimeType =
            Enumeration.ResponseMimeType.MAP.get(
                request.getProperties().get(
                    PropertyDefinition.ResponseMimeType.name()));
        if (mimeType == null) {
            mimeType = Enumeration.ResponseMimeType.SOAP;
        }
        return mimeType;
    }

    static abstract class MDDataSet implements QueryResult {
        protected final CellSet cellSet;

        static class CellProperty {
            String name;
            String alias;
            String xsdType;

            public CellProperty(String name, String alias, String xsdType) {
                this.name = name;
                this.alias = alias;
                this.xsdType = xsdType;
            }

            public String getName() {return this.name; }
            public String getAlias() {return this.alias; }
            public String getXsdType() {return this.xsdType; }
        }

        protected static Map<String, CellProperty> cellPropertyMap =new HashMap<String, CellProperty>() {{
            put("CELL_ORDINAL", new CellProperty("CELL_ORDINAL", "CellOrdinal", "xsd:unsignedInt"));
            put("VALUE", new CellProperty("VALUE", "Value", null));
            put("FORMATTED_VALUE", new CellProperty("FORMATTED_VALUE", "FmtValue", "xsd:string"));
            put("FORMAT_STRING", new CellProperty("FORMAT_STRING", "FormatString", "xsd:string"));
            put("LANGUAGE", new CellProperty("LANGUAGE", "Language", "xsd:unsignedInt"));
            put("BACK_COLOR", new CellProperty("BACK_COLOR", "BackColor", "xsd:unsignedInt"));
            put("FORE_COLOR", new CellProperty("FORE_COLOR", "ForeColor", "xsd:unsignedInt"));
            put("FONT_FLAGS", new CellProperty("FONT_FLAGS", "FontFlags", "xsd:int"));
            // The rest of the cell properties SSAS knows. Excel asks for some of
            // them (FONT_NAME, FONT_SIZE, ACTION_TYPE...), and a name missing here
            // used to fail the whole query after it had run.
            put("FONT_NAME", new CellProperty("FONT_NAME", "FontName", "xsd:string"));
            put("FONT_SIZE", new CellProperty("FONT_SIZE", "FontSize", "xsd:unsignedShort"));
            put("NON_EMPTY_BEHAVIOR", new CellProperty("NON_EMPTY_BEHAVIOR", "NonEmptyBehavior", "xsd:string"));
            put("SOLVE_ORDER", new CellProperty("SOLVE_ORDER", "SolveOrder", "xsd:int"));
            put("UPDATEABLE", new CellProperty("UPDATEABLE", "Updateable", "xsd:unsignedInt"));
            put("VISIBLE", new CellProperty("VISIBLE", "Visible", "xsd:boolean"));
            put("EXPRESSION", new CellProperty("EXPRESSION", "Expression", "xsd:string"));
            put("ACTION_TYPE", new CellProperty("ACTION_TYPE", "ActionType", "xsd:unsignedInt"));
        }};

        protected static final List<Property> defaultProps =
            Arrays.asList(
                rename(StandardMemberProperty.MEMBER_UNIQUE_NAME, "UName"),
                rename(StandardMemberProperty.MEMBER_CAPTION, "Caption"),
                rename(StandardMemberProperty.LEVEL_UNIQUE_NAME, "LName"),
                rename(StandardMemberProperty.LEVEL_NUMBER, "LNum"),
                rename(StandardMemberProperty.DISPLAY_INFO, "DisplayInfo"));

        protected static final Map<String, StandardMemberProperty> longProps =
            new HashMap<String, StandardMemberProperty>();

        static {
            longProps.put("UName", StandardMemberProperty.MEMBER_UNIQUE_NAME);
            longProps.put("Caption", StandardMemberProperty.MEMBER_CAPTION);
            longProps.put("LName", StandardMemberProperty.LEVEL_UNIQUE_NAME);
            longProps.put("LNum", StandardMemberProperty.LEVEL_NUMBER);
            longProps.put("DisplayInfo", StandardMemberProperty.DISPLAY_INFO);
        }

        protected MDDataSet(CellSet cellSet) {
            this.cellSet = cellSet;
        }

        public void close() throws SQLException {
            // Engine .129: the statement too, then its connection. Closing only the connection
            // left the statement (and its cell set) in the server's statement map until the
            // XML/A session ended: one per Execute for as long as a report stayed open.
            final org.olap4j.OlapStatement statement = cellSet.getStatement();
            final java.sql.Connection connection = statement.getConnection();
            try {
                statement.close();
            } finally {
                connection.close();
            }
        }

        private static Property rename(
            final Property property,
            final String name)
        {
            return new Property() {
                public Datatype getDatatype() {
                    return property.getDatatype();
                }

                public Set<TypeFlag> getType() {
                    return property.getType();
                }

                public ContentType getContentType() {
                    return property.getContentType();
                }

                public String getName() {
                    return name;
                }

                public String getUniqueName() {
                    return property.getUniqueName();
                }

                public String getCaption() {
                    return property.getCaption();
                }

                public String getDescription() {
                    return property.getDescription();
                }

                public boolean isVisible() {
                    return property.isVisible();
                }
            };
        }
    }

    static class MDDataSet_Multidimensional extends MDDataSet {
        private List<Hierarchy> slicerAxisHierarchies;
        private final boolean omitDefaultSlicerInfo;
        private final boolean json;
        private XmlaUtil.ElementNameEncoder encoder =
            XmlaUtil.ElementNameEncoder.INSTANCE;
        private XmlaExtra extra;
        private OlapConnection connection;
        private mondrian.olap4j.MondrianOlap4jConnection mondrianOlap4jConnection;
        private List<String> queryCellPropertyNames = new ArrayList<String> ();

        protected MDDataSet_Multidimensional(
            CellSet cellSet,
            OlapConnection connection,
            boolean omitDefaultSlicerInfo,
            boolean json)
            throws SQLException
        {
            super(cellSet);
            this.omitDefaultSlicerInfo = omitDefaultSlicerInfo;
            this.json = json;
            this.mondrianOlap4jConnection =
                    (mondrian.olap4j.MondrianOlap4jConnection)cellSet.getStatement().getConnection();
            this.connection = connection;
            this.extra = getExtra(cellSet.getStatement().getConnection());

            final boolean matchCase =
                    MondrianProperties.instance().CaseSensitive.get();
            final mondrian.server.Statement statement =
                    (mondrian.server.Statement) cellSet.getStatement();
            for(QueryPart queryPart: statement.getQuery().getCellProperties()){
                mondrian.olap.CellProperty cellProperty = (mondrian.olap.CellProperty)queryPart;
                mondrian.olap.Property property = mondrian.olap.Property.lookup(cellProperty.toString(), matchCase);
                String propertyName = ((mondrian.olap.Id.NameSegment)
                        mondrian.olap.Util.parseIdentifier(cellProperty.toString()).get(0)).name;
                // Like SSAS, ignore a cell property it has no element for
                // (DATATYPE, a typo...) rather than fail the query.
                String upperName = propertyName == null ? null : propertyName.toUpperCase();
                if (cellPropertyMap.containsKey(upperName)
                    && !queryCellPropertyNames.contains(upperName))
                {
                    queryCellPropertyNames.add(upperName);
                }
            }
            if(queryCellPropertyNames.size() == 0) {
                queryCellPropertyNames.add("VALUE");
                queryCellPropertyNames.add("FORMATTED_VALUE");
            }
        }

        public void unparse(SaxWriter writer)
            throws SAXException, OlapException, SQLException
        {
            olapInfo(writer);
            axes(writer);
            cellData(writer);
        }

        public void metadata(SaxWriter writer) {
            writer.verbatim(MD_DATA_SET_XML_SCHEMA);
        }

        private void olapInfo(SaxWriter writer) throws OlapException {
            // What are all of the cube's hierachies
            Cube cube = cellSet.getMetaData().getCube();

            writer.startElement("OlapInfo");
            writer.startElement("CubeInfo");
            writer.startElement("Cube");
            writer.textElement("CubeName", cube.getName());
            java.text.Format formatter =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
            String formattedDate =
                    formatter.format(this.extra.getSchemaLoadDate(this.mondrianOlap4jConnection.getMondrianOlap4jSchema()));
            writer.startElement("LastDataUpdate", "xmlns", NS_AS_ENGINE);
            writer.characters(formattedDate);
            writer.endElement();
            writer.startElement("LastSchemaUpdate", "xmlns", NS_AS_ENGINE);
            writer.characters(formattedDate);
            writer.endElement();
            writer.endElement();
            writer.endElement(); // CubeInfo

            // create AxesInfo for axes
            // -----------
            writer.startSequence("AxesInfo", "AxisInfo");
            final List<CellSetAxis> axes = cellSet.getAxes();
            List<Hierarchy> axisHierarchyList = new ArrayList<Hierarchy>();
            for (int i = 0; i < axes.size(); i++) {
                List<Hierarchy> hiers =
                    axisInfo(writer, axes.get(i), "Axis" + i);
                axisHierarchyList.addAll(hiers);
            }
            ///////////////////////////////////////////////
            // create AxesInfo for slicer axes
            //
            List<Hierarchy> hierarchies;
            CellSetAxis slicerAxis = cellSet.getFilterAxis();
            if (omitDefaultSlicerInfo) {
                hierarchies =
                    axisInfo(
                        writer, slicerAxis, "SlicerAxis");
            } else {
                // The slicer axes contains the default hierarchy
                // of each dimension not seen on another axis.
                List<Dimension> unseenDimensionList =
                    new ArrayList<Dimension>(cube.getDimensions());
                for (Hierarchy hier1 : axisHierarchyList) {
                    unseenDimensionList.remove(hier1.getDimension());
                }
                hierarchies = new ArrayList<Hierarchy>();
                for (Dimension dimension : unseenDimensionList) {
                    for (Hierarchy hierarchy : dimension.getHierarchies()) {
                        hierarchies.add(hierarchy);
                    }
                }
                writer.startElement(
                    "AxisInfo",
                    "name", "SlicerAxis");
                writeHierarchyInfo(
                    writer, hierarchies,
                    getProps(slicerAxis.getAxisMetaData()));
                writer.endElement(); // AxisInfo
            }
            slicerAxisHierarchies = hierarchies;
            //
            ///////////////////////////////////////////////

            writer.endSequence(); // AxesInfo

            // -----------
            writer.startElement("CellInfo");

            for(String cellPropertyName: queryCellPropertyNames){
                if(cellPropertyName != null) {
                    cellPropertyName = cellPropertyName.toUpperCase();
                }
                CellProperty cellProperty = cellPropertyMap.get(cellPropertyName);
                List<Object> values = new ArrayList<Object>();
                values.add("name");
                values.add(cellPropertyName);
                if(cellProperty != null && cellProperty.getXsdType() != null) {
                    values.add("type");
                    values.add(cellProperty.getXsdType());
                }

                writer.element(cellProperty.getAlias(), values.toArray());
            }

            writer.endElement(); // CellInfo
            // -----------
            writer.endElement(); // OlapInfo
        }

        private List<Hierarchy> axisInfo(
            SaxWriter writer,
            CellSetAxis axis,
            String axisName)
        {
            writer.startElement(
                "AxisInfo",
                "name", axisName);

            List<Hierarchy> hierarchies;
            List<Property> props = new ArrayList<>(getProps(axis.getAxisMetaData()));
            Iterator<org.olap4j.Position> it = axis.getPositions().iterator();
            if (it.hasNext()) {
                final org.olap4j.Position position = it.next();
                hierarchies = new ArrayList<Hierarchy>();
                for (Member member : position.getMembers()) {
                    hierarchies.add(member.getHierarchy());
                }
            } else {
                hierarchies = axis.getAxisMetaData().getHierarchies();
            }

            // remove a property without a valid associated hierarchy
            props.removeIf(prop -> !isValidProp(axis.getPositions(), prop));

            writeHierarchyInfo(writer, hierarchies, props);

            writer.endElement(); // AxisInfo

            return hierarchies;
        }

        private boolean isValidProp(List<Position> positions, Property prop) {
            if(!(prop instanceof IMondrianOlap4jProperty)){
                return true;
            }

            for (Position pos : positions){
                if(pos.getMembers().stream()
                        .anyMatch(member -> Objects.nonNull(getHierarchyProperty(member, prop)))){
                    return true;
                }
            }
            return false;
        }

        private void writeHierarchyInfo(
            SaxWriter writer,
            List<Hierarchy> hierarchies,
            List<Property> props)
        {
            writer.startSequence(null, "HierarchyInfo");
            for (Hierarchy hierarchy : hierarchies) {
                writer.startElement(
                    "HierarchyInfo", "name", hierarchy.getUniqueName());
                for (final Property prop : props) {
                    if (prop instanceof IMondrianOlap4jProperty) {
                        writeProperty(writer, hierarchy, prop);
                    } else {
                        writeElement(writer, hierarchy, prop);
                    }
                }
                writer.endElement();
            }
            writer.endSequence(); // "HierarchyInfo"
        }

        private void writeProperty(
            SaxWriter writer, Hierarchy hierarchy,
            final Property prop)
        {
            IMondrianOlap4jProperty currentProperty =
                (IMondrianOlap4jProperty) prop;
            String thisHierarchyName = hierarchy.getName();
            String thatHierarchiName = currentProperty.getLevel()
                .getHierarchy().getName();
            if (thisHierarchyName.equals(thatHierarchiName)) {
                writeElement(writer, hierarchy, prop);
            }
        }

        private void writeElement(
            SaxWriter writer, Hierarchy hierarchy,
            final Property prop)
        {
            final String encodedProp = encoder
                .encode(prop.getName());
            final Object[] attributes = getAttributes(
                prop, hierarchy);
            writer.element(encodedProp, attributes);
        }

        private Object[] getAttributes(Property prop, Hierarchy hierarchy) {
            Property longProp = longProps.get(prop.getName());
            if (longProp == null) {
                longProp = prop;
            }
            List<Object> values = new ArrayList<Object>();
            values.add("name");
            values.add(
                hierarchy.getUniqueName()
                + "."
                + Util.quoteMdxIdentifier(longProp.getName()));
            if (!(longProp instanceof IMondrianOlap4jProperty)) {
                values.add("type");
                values.add(getXsdType(longProp));
            }
            return values.toArray();
        }

        private String getXsdType(Property property) {
            Datatype datatype = property.getDatatype();
            switch (datatype) {
            case UNSIGNED_INTEGER:
                return RowsetDefinition.Type.UnsignedInteger.columnType;
            case DOUBLE:
                return RowsetDefinition.Type.Double.columnType;
            case LARGE_INTEGER:
                return RowsetDefinition.Type.Long.columnType;
            case INTEGER:
                return RowsetDefinition.Type.Integer.columnType;
            case BOOLEAN:
                return RowsetDefinition.Type.Boolean.columnType;
            default:
                return RowsetDefinition.Type.String.columnType;
            }
        }

        private static boolean DEFAULT_BOOLEAN;
        private static byte DEFAULT_BYTE;
        private static short DEFAULT_SHORT;
        private static int DEFAULT_INT;
        private static long DEFAULT_LONG;
        private static float DEFAULT_FLOAT;
        private static double DEFAULT_DOUBLE;

        private Object getDefaultValue(Property property) {
            Datatype datatype = property.getDatatype();
            switch (datatype) {
                case UNSIGNED_INTEGER:
                    return DEFAULT_INT;
                case DOUBLE:
                    return DEFAULT_DOUBLE;
                case LARGE_INTEGER:
                    return DEFAULT_LONG;
                case INTEGER:
                    return DEFAULT_INT;
                case BOOLEAN:
                    return DEFAULT_BOOLEAN;
                default:
                    return null;
            }
        }

        private void axes(SaxWriter writer) throws OlapException, SQLException {
            writer.startSequence("Axes", "Axis");
            //axis(writer, result.getSlicerAxis(), "SlicerAxis");
            final List<CellSetAxis> axes = cellSet.getAxes();
            for (int i = 0; i < axes.size(); i++) {
                final CellSetAxis axis = axes.get(i);
                final List<Property> props = getProps(axis.getAxisMetaData());
                axis(writer, axis, props, "Axis" + i);
            }

            ////////////////////////////////////////////
            // now generate SlicerAxis information
            //

            CellSetAxis slicerAxis = cellSet.getFilterAxis();
            if (omitDefaultSlicerInfo) {
                // We always write a slicer axis. There are two 'empty' cases:
                // zero positions (which happens when the WHERE clause evalutes
                // to an empty set) or one position containing a tuple of zero
                // members (which happens when there is no WHERE clause) and we
                // need to be able to distinguish between the two.

                if(slicerAxisHierarchies.size() > 0) {
                    axis(
                            writer,
                            slicerAxis,
                            getProps(slicerAxis.getAxisMetaData()),
                            "SlicerAxis");
                }
            } else {
                List<Hierarchy> hierarchies = slicerAxisHierarchies;
                writer.startElement(
                    "Axis",
                    "name", "SlicerAxis");
                writer.startSequence("Tuples", "Tuple");
                writer.startSequence("Tuple", "Member");

                Map<String, Integer> memberMap = new HashMap<String, Integer>();
                Member positionMember;
                final List<Position> slicerPositions =
                    slicerAxis.getPositions();
                if (slicerPositions != null
                    && slicerPositions.size() > 0)
                {
                    final Position pos0 = slicerPositions.get(0);
                    int i = 0;
                    for (Member member : pos0.getMembers()) {
                        memberMap.put(member.getHierarchy().getName(), i++);
                    }
                }

                final List<Member> slicerMembers =
                    slicerPositions.isEmpty()
                        ? Collections.<Member>emptyList()
                        : slicerPositions.get(0).getMembers();
                for (Hierarchy hierarchy : hierarchies) {
                    // Find which member is on the slicer.
                    // If it's not explicitly there, use the default member.
                    Member member = hierarchy.getDefaultMember();
                    final Integer indexPosition =
                        memberMap.get(hierarchy.getName());
                    if (indexPosition != null) {
                        positionMember = slicerMembers.get(indexPosition);
                    } else {
                        positionMember = null;
                    }
                    for (Member slicerMember : slicerMembers) {
                        if (slicerMember.getHierarchy().equals(hierarchy)) {
                            member = slicerMember;
                            break;
                        }
                    }

                    if (member != null) {
                        if (positionMember != null) {
                            writeMember(
                                writer, positionMember, null,
                                slicerPositions.get(0), indexPosition,
                                getProps(slicerAxis.getAxisMetaData()));
                        } else {
                            slicerAxis(
                                writer, member,
                                getProps(slicerAxis.getAxisMetaData()));
                        }
                    } else {
                        LOGGER.warn(
                            "Can not create SlicerAxis: "
                            + "null default member for Hierarchy "
                            + hierarchy.getUniqueName());
                    }
                }
                writer.endSequence(); // Tuple
                writer.endSequence(); // Tuples
                writer.endElement(); // Axis
            }

            //
            ////////////////////////////////////////////

            writer.endSequence(); // Axes
        }

        private List<Property> getProps(CellSetAxisMetaData queryAxis) {
            if (queryAxis == null) {
                return defaultProps;
            }
            return CompositeList.of(
                defaultProps,
                queryAxis.getProperties());
        }

        private void axis(
            SaxWriter writer,
            CellSetAxis axis,
            List<Property> props,
            String axisName) throws OlapException, SQLException
        {
            writer.startElement(
                "Axis",
                "name", axisName);
            writer.startSequence("Tuples", "Tuple");

            HashMap<Level, HashSet<mondrian.olap.Member>> levelMembers = new HashMap<>();

            for (Position p : axis.getPositions()) {
                for (Member member : p.getMembers()) {
                    Level level = member.getLevel();
                    if(!levelMembers.containsKey(level)){
                        levelMembers.put(level, new HashSet<mondrian.olap.Member>());
                    }
                    levelMembers.get(level)
                            .add(((mondrian.olap4j.MondrianOlap4jMember)member).getOlapMember());
                }
            }

            mondrian.rolap.RolapConnection rolapConnection =
                    ((mondrian.olap4j.MondrianOlap4jConnection)this.connection).getMondrianConnection();
            final mondrian.server.Statement statement =
                    (mondrian.server.Statement) cellSet.getStatement();

            for(Map.Entry<Level, HashSet<mondrian.olap.Member>> entry : levelMembers.entrySet()) {
                Level level = entry.getKey();
                ArrayList<mondrian.olap.Member> members = new ArrayList<>( entry.getValue() );

                if (members.size() > 0
                        && members.get(0).getLevel().getChildLevel() != null
                        && !members.get(0).getLevel().isAll()) {
                    Locus.execute(
                            rolapConnection,
                            "MondrianOlap4jMember.getChildMembers",
                            new Locus.Action<List<mondrian.olap.Member>>() {
                                public List<mondrian.olap.Member> execute() {
                                    return
                                            statement.getQuery().getSchemaReader(true).getMemberChildren(members);
                                }
                            });
                }
            }

            List<Position> positions = axis.getPositions();
            Iterator<Position> pit = positions.iterator();
            Position prevPosition = null;
            Position position = pit.hasNext() ? pit.next() : null;
            Position nextPosition = pit.hasNext() ? pit.next() : null;
            while (position != null) {
                writer.startSequence("Tuple", "Member");
                int k = 0;
                for (Member member : position.getMembers()) {
                    writeMember(
                        writer, member, prevPosition, nextPosition, k++, props);
                }
                writer.endSequence(); // Tuple
                prevPosition = position;
                position = nextPosition;
                nextPosition = pit.hasNext() ? pit.next() : null;
            }
            writer.endSequence(); // Tuples
            writer.endElement(); // Axis
        }

        private void writeMember(
            SaxWriter writer, Member member, Position prevPosition,
            Position nextPosition, int k, List<Property> props)
            throws OlapException
        {
            writer.startElement(
                "Member", "Hierarchy", member.getHierarchy().getUniqueName());
            for (final Property prop : props) {
                Object value = null;
                Property longProp = (longProps.get(prop.getName()) != null)
                    ? longProps.get(prop.getName()) : prop;
                if (longProp == StandardMemberProperty.DISPLAY_INFO) {
                    Integer childrenCard = (Integer) member
                        .getPropertyValue(
                            StandardMemberProperty.CHILDREN_CARDINALITY);
                    value = calculateDisplayInfo(
                        prevPosition, nextPosition, member, k, childrenCard);
                } else if (longProp == StandardMemberProperty.DEPTH) {
                    value = member.getDepth();
                } else {
                    if(longProp instanceof IMondrianOlap4jProperty) {
                        IMondrianOlap4jProperty currentProperty =
                                (IMondrianOlap4jProperty) longProp;
                        String thisHierarchyName = member.getHierarchy().getName();
                        String thatHierarchyName = currentProperty.getLevel()
                                .getHierarchy().getName();
                        if (thisHierarchyName.equals(thatHierarchyName)) {
                            value = getHierarchyProperty(member, longProp);
                        }
                        else {
                            // Property belongs to other hierarchy
                            continue;
                        }
                    }
                    else {
                        value = member.getPropertyValue(longProp);
                    }
                }
                if(longProp != prop && value == null) {
                    value = getDefaultValue(prop);
                }
                if (value != null) {
                    if(longProp instanceof IMondrianOlap4jProperty) {
                        writer.startElement(
                                encoder.encode(prop.getName()),
                                "xsi:type", getXsdType(prop));
                        writer.characters(value);
                        writer.endElement();
                    }
                    else {
                        writer.textElement(encoder.encode(prop.getName()), value);
                    }
                }
            }
            writer.endElement(); // Member
        }

        private Object getHierarchyProperty(
            Member member, Property longProp)
        {
            IMondrianOlap4jProperty currentProperty =
                (IMondrianOlap4jProperty) longProp;
            String thisHierarchyName = member.getHierarchy().getName();
            String thatHierarchyName = currentProperty.getLevel()
                .getHierarchy().getName();
            if (thisHierarchyName.equals(thatHierarchyName)) {
                try {
                    return member.getPropertyValue(currentProperty);
                } catch (OlapException e) {
                    throw new XmlaException(
                            SERVER_FAULT_FC,
                            HSB_BAD_PROPERTIES_LIST_CODE,
                            HSB_BAD_PROPERTIES_LIST_FAULT_FS,
                            e);
                }
            }
            // if property doesn't belong to current hierarchy return null
            return null;
        }

        private void slicerAxis(
            SaxWriter writer, Member member, List<Property> props)
            throws OlapException
        {
            writer.startElement(
                "Member",
                "Hierarchy", member.getHierarchy().getUniqueName());
            for (Property prop : props) {
                Object value;
                Property longProp = longProps.get(prop.getName());
                if (longProp == null) {
                    longProp = prop;
                }
                if (longProp == StandardMemberProperty.DISPLAY_INFO) {
                    Integer childrenCard =
                        (Integer) member.getPropertyValue(
                            StandardMemberProperty.CHILDREN_CARDINALITY);
                    // NOTE: don't know if this is correct for
                    // SlicerAxis
                    int displayInfo = 0xffff & childrenCard;
/*
                    int displayInfo =
                        calculateDisplayInfo((j == 0 ? null : positions[j - 1]),
                          (j + 1 == positions.length ? null : positions[j + 1]),
                          member, k, childrenCard.intValue());
*/
                    value = displayInfo;
                } else if (longProp == StandardMemberProperty.DEPTH) {
                    value = member.getDepth();
                } else {
                    value = member.getPropertyValue(longProp);
                }
                if(value == null) {
                    value = getDefaultValue(prop);
                }
                if (value != null) {
                    writer.textElement(
                        encoder.encode(prop.getName()), value);
                }
            }
            writer.endElement(); // Member
        }

        private int calculateDisplayInfo(
            Position prevPosition,
            Position nextPosition,
            Member currentMember,
            int memberOrdinal,
            int childrenCount)
        {
            int displayInfo = 0xffff & childrenCount;

            if (nextPosition != null) {
                Member nextMember =
                    nextPosition.getMembers().get(memberOrdinal);
                String nextParentUName = parentUniqueName(nextMember);
                if (currentMember.equals(nextMember.getParentMember())) {
                    displayInfo |= 0x10000;
                }
            }
            if (prevPosition != null) {
                String currentParentUName = parentUniqueName(currentMember);
                Member prevMember =
                    prevPosition.getMembers().get(memberOrdinal);
                String prevParentUName = parentUniqueName(prevMember);
                if (currentParentUName != null
                    && currentParentUName.equals(prevParentUName))
                {
                    displayInfo |= 0x20000;
                }
            }
            return displayInfo;
        }

        private String parentUniqueName(Member member) {
            final Member parent = member.getParentMember();
            if (parent == null) {
                return null;
            }
            return parent.getUniqueName();
        }

        private void cellData(SaxWriter writer) {
            writer.startSequence("CellData", "Cell");
            final int axisCount = cellSet.getAxes().size();
            List<Integer> pos = new ArrayList<Integer>();
            for (int i = 0; i < axisCount; i++) {
                pos.add(-1);
            }
            int[] cellOrdinal = new int[] {0};

            int axisOrdinal = axisCount - 1;
            recurse(writer, pos, axisOrdinal, cellOrdinal);

            writer.endSequence(); // CellData
        }

        private void recurse(
            SaxWriter writer,
            List<Integer> pos,
            int axisOrdinal,
            int[] cellOrdinal)
        {
            if (axisOrdinal < 0) {
                emitCell(writer, pos, cellOrdinal[0]++);
            } else {
                CellSetAxis axis = cellSet.getAxes().get(axisOrdinal);
                List<Position> positions = axis.getPositions();
                for (int i = 0, n = positions.size(); i < n; i++) {
                    pos.set(axisOrdinal, i);
                    recurse(writer, pos, axisOrdinal - 1, cellOrdinal);
                }
            }
        }

        private void emitCell(
            SaxWriter writer,
            List<Integer> pos,
            int ordinal)
        {
            Cell cell = cellSet.getCell(pos);

            Boolean allPropertyIsEmpty = true;
            for(String propertyName: this.queryCellPropertyNames) {
                // LANGUAGE is the connection's LCID on every cell; it does not
                // make an empty cell worth sending
                if (propertyName != null && propertyName.equalsIgnoreCase("LANGUAGE")) {
                    continue;
                }
                if(((mondrian.olap4j.MondrianOlap4jCell)cell).getRolapCell().getPropertyValue(propertyName) != null) {
                    allPropertyIsEmpty = false;
                    break;
                }
            }

            if (cell.isNull() && allPropertyIsEmpty && ordinal != 0)
            {
                // Ignore null cell like MS AS, except for Oth ordinal
                return;
            }

            writer.startElement(
                "Cell",
                "CellOrdinal", ordinal);
            for(String propertyName: this.queryCellPropertyNames){
                if(propertyName != null) {
                    propertyName = propertyName.toUpperCase();
                }
                if(propertyName.equals("CELL_ORDINAL")) {
                    continue;
                }
                mondrian.olap4j.MondrianOlap4jCell mondrianOlap4jCell = (mondrian.olap4j.MondrianOlap4jCell)cell;
                Object value = mondrianOlap4jCell.getRolapCell().getPropertyValue(propertyName);
                if (value == null) {
                    continue;
                }

                if (!json && StandardCellProperty.VALUE.getName().equals(propertyName)) {
                    if (cell.isNull()) {
                        // Return cell without value as in case of AS2005
                        continue;
                    }
                    final String dataType =
                        (String) cell.getPropertyValue(
                            StandardCellProperty.DATATYPE);

                    //final ValueInfo vi = new ValueInfo(dataType, value);
                    //will always get real datatype (see ValueInfo logic)
                    final ValueInfo vi = new ValueInfo(null, value);

                    final String valueType = multidimensionalValueType(vi);
                    final String valueString;
                    if (vi.value instanceof Double && (Double)vi.value == Double.POSITIVE_INFINITY){
                        valueString = "INF";
                    } else if (vi.isDecimal) {
                        valueString =
                            XmlaUtil.normalizeNumericString(
                                vi.value.toString());
                    } else {
                        valueString = vi.value.toString();
                    }

                    writer.startElement(
                            this.cellPropertyMap.get(propertyName).getAlias(),
                            "xsi:type", valueType);
                    writer.characters(valueString);
                    writer.endElement();
                } else {
                    writer.textElement(this.cellPropertyMap.get(propertyName).getAlias(), value);
                }
            }
            writer.endElement(); // Cell
        }
    }

    static abstract class ColumnHandler {
        protected final String name;
        protected final String encodedName;

        protected ColumnHandler(String name) {
            this.name = name;
            this.encodedName =
                XmlaUtil.ElementNameEncoder.INSTANCE.encode(name);
        }

        abstract void write(SaxWriter writer, Cell cell, Member[] members)
            throws OlapException;
        abstract void metadata(SaxWriter writer);
    }


    /**
     * Callback to handle one column, representing the combination of a
     * level and a property (e.g. [Store].[Store State].[MEMBER_UNIQUE_NAME])
     * in a flattened dataset.
     */
    static class CellColumnHandler extends ColumnHandler {

        /** The DATATYPE a calculated member gives its cells to be written as xsd:long. */
        static final String INT64 = "Int64";

        CellColumnHandler(String name) {
            super(name);
        }

        /** A date or a time stamp as xsd:dateTime, without a time zone; null for any other value. */
        static String xsdDateTime(Object value) {
            if (value instanceof java.sql.Time
                || !(value instanceof java.util.Date)
                && !(value instanceof java.time.temporal.Temporal))
            {
                return null;
            }
            try {
                return new java.sql.Timestamp(
                    mondrian.olap.fun.FunUtil.toDate(value).getTime())
                    .toLocalDateTime()
                    .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            } catch (ClassCastException e) {
                // a time of day alone
                return null;
            }
        }

        public void metadata(SaxWriter writer) {
            writer.element(
                "xsd:element",
                "minOccurs", 0,
                "name", encodedName,
                "sql:field", name);
        }

        public void write(
            SaxWriter writer, Cell cell, Member[] members)
        {
            if (cell.isNull()) {
                return;
            }
            Object value = cell.getValue();
            final String dataType = (String)
                cell.getPropertyValue(StandardCellProperty.DATATYPE);

            // A column that declares DATATYPE 'Int64' is written xsd:long, as Analysis Services
            // writes a DAX whole number. Power BI's batched matrix body (SUBSTITUTEWITHINDEX's
            // ColumnIndex) needs it (Desktop 2.159, 2026-12-22): xsd:double failed with
            // InvalidCastException in IndexBasedCorrelationGovernor, xsd:int with "Failed to get
            // the value of the column" from the data reader; xsd:long renders. ValueInfo would
            // write the small index as xsd:integer. Engine .129.
            if (INT64.equals(dataType) && value instanceof Number) {
                writer.startElement(encodedName, "xsi:type", XSD_LONG);
                writer.characters(String.valueOf(((Number) value).longValue()));
                writer.endElement();
                return;
            }

            // A date column is declared DateTime in the model Power BI reads (CSDL), and was
            // answered with text, "1997-01-01 00:00:00.0". Engine .141.
            final String dateTime = xsdDateTime(value);
            if (dateTime != null) {
                writer.startElement(encodedName, "xsi:type", XSD_DATE_TIME);
                writer.characters(dateTime);
                writer.endElement();
                return;
            }

            final ValueInfo vi = new ValueInfo(dataType, value);
            final String valueType = vi.valueType;
            value = vi.value;
            boolean isDecimal = vi.isDecimal;

            String valueString = value.toString();

            writer.startElement(
                encodedName,
                "xsi:type", valueType);
            if (isDecimal) {
                valueString = XmlaUtil.normalizeNumericString(valueString);
            }
            writer.characters(valueString);
            writer.endElement();
        }
    }

    /**
     * Callback to handle one column, representing the combination of a
     * level and a property (e.g. [Store].[Store State].[MEMBER_UNIQUE_NAME])
     * in a flattened dataset.
     */
    static class MemberColumnHandler extends ColumnHandler {
        private final Property property;
        private final Level level;
        private final int memberOrdinal;

        public MemberColumnHandler(
                String name, Property property, Level level, int memberOrdinal)
        {
            super(name);
            this.property = property;
            this.level = level;
            this.memberOrdinal = memberOrdinal;
        }

        public void metadata(SaxWriter writer) {
            writer.element(
                "xsd:element",
                "minOccurs", 0,
                "name", encodedName,
                "sql:field", name,
                "type", XSD_STRING);
        }

        public void write(
            SaxWriter writer, Cell cell, Member[] members) throws OlapException
        {
            Member member = members[memberOrdinal];
            final int depth = level.getDepth();
            // Compare the member's *level* depth, not Member.getDepth(). The two agree for
            // every ordinary member (RolapMemberBase.getDepth() returns getLevel().getDepth(),
            // and DelegatingRolapMember forwards it), but a parent-child member reports its
            // depth in the tree instead (SqlMemberSource.RolapParentChildMember) while every
            // member of the hierarchy shares a single level. Walking by that tree depth climbed
            // to an ancestor and wrote *its* property here, so a flattened result showed the
            // root member's value on every row - e.g. FoodMart HR's [Employees], whose
            // MEMBER_CAPTION column came back "Sheri Nowmer" for every employee.
            // Using the level's depth on both sides also makes the comparison consistent about
            // MondrianOlap4jLevel's role-based depth offset, which Member.getDepth() does not
            // apply.
            if (member.getLevel().getDepth() < depth) {
                // This column deals with a level below the current member.
                // There is no value to write.
                return;
            }
            while (member.getLevel().getDepth() > depth) {
                member = member.getParentMember();
            }
            final Object propertyValue = member.getPropertyValue(property);
            if (propertyValue == null) {
                return;
            }

            writer.startElement(encodedName);
            writer.characters(propertyValue.toString());
            writer.endElement();
        }
    }

    static class MDDataSet_Tabular extends MDDataSet {
        private final boolean empty;
        private final int[] pos;
        private final List<Integer> posList;
        private final int axisCount;
        private int cellOrdinal;

        private static final List<Property> MemberCaptionIdArray =
            Collections.<Property>singletonList(
                StandardMemberProperty.MEMBER_CAPTION);

        private final Member[] members;
        private final ColumnHandler[] columnHandlers;

        public MDDataSet_Tabular(CellSet cellSet) {
            super(cellSet);
            final List<CellSetAxis> axes = cellSet.getAxes();
            axisCount = axes.size();
            pos = new int[axisCount];
            posList = new IntList(pos);

            Query query = ((mondrian.olap4j.MondrianOlap4jCellSet)this.cellSet).getQuery();

            // Count dimensions, and deduce list of levels which appear on
            // non-COLUMNS axes.
            boolean empty = false;
            int dimensionCount = 0;
            for (int i = axes.size() - 1; i > 0; i--) {
                CellSetAxis axis = axes.get(i);
                if (axis.getPositions().size() == 0) {
                    // If any axis is empty, the whole data set is empty.
                    empty = true;
                    continue;
                }
                dimensionCount +=
                    axis.getPositions().get(0).getMembers().size();
            }

            // Build a list of the lowest level used on each non-COLUMNS axis.
            Level[] levels = new Level[dimensionCount];
            List<ColumnHandler> columnHandlerList =
                new ArrayList<ColumnHandler>();
            int memberOrdinal = 0;
            if (!empty) {
                for (int i = axes.size() - 1; i > 0; i--) {
                    final CellSetAxis axis = axes.get(i);
                    final int z0 = memberOrdinal; // save ordinal so can rewind
                    final List<Position> positions = axis.getPositions();
                    int jj = 0;
                    for (Position position : positions) {
                        memberOrdinal = z0; // rewind to start
                        for (Member member : position.getMembers()) {
                            if (jj == 0
                                || member.getLevel().getDepth()
                                > levels[memberOrdinal].getDepth())
                            {
                                levels[memberOrdinal] = member.getLevel();
                            }
                            memberOrdinal++;
                        }
                        jj++;
                    }

                    // Now we know the lowest levels on this axis, add
                    // properties.
                    List<Property> dimProps =
                        axis.getAxisMetaData().getProperties();
                    if (dimProps.size() == 0) {
                        dimProps = MemberCaptionIdArray;
                    }
                    for (int j = z0; j < memberOrdinal; j++) {
                        Level level = levels[j];
                        for (int k = 0; k <= level.getDepth(); k++) {
                            final Level level2 =
                                level.getHierarchy().getLevels().get(k);
                            if (level2.getLevelType() == Level.Type.ALL) {
                                continue;
                            }
                            for (Property dimProp : dimProps) {
                                String name = level2.getUniqueName() + "."
                                        + Util.quoteMdxIdentifier(dimProp.getName());
                                name = query.columnAliases.getOrDefault(name, name);
                                columnHandlerList.add(
                                    new MemberColumnHandler(
                                            name, dimProp, level2, j));
                            }
                        }
                    }
                }
            }
            this.members = new Member[memberOrdinal + 1];

            // Deduce the list of column headings.
            if (axes.size() > 0
                && axes.get(0).getPositions().isEmpty())
            {
                // No positions on COLUMNS: an empty slicer, or a filter that left nothing. The
                // rowset is empty, but its schema is not -- a client that asked for these columns
                // still has to be told what they are. Power BI reads the column list before the
                // rows and fails on a missing one ("Failed to get the ordinal of column ... Column
                // count: 0"), where zero rows are fine. So the headings come from the COLUMNS
                // expression itself when it is a plain list of members, which is what the DAX
                // compiler always writes.
                empty = true;
                for (String name : declaredColumnNames(query)) {
                    columnHandlerList.add(
                        new CellColumnHandler(
                            query.columnAliases.getOrDefault(name, name)));
                }
            } else if (axes.size() > 0) {
                CellSetAxis columnsAxis = axes.get(0);
                for (Position position : columnsAxis.getPositions()) {
                    String name = null;
                    int j = 0;
                    for (Member member : position.getMembers()) {
                        if (j == 0) {
                            name = member.getUniqueName();
                        } else {
                            name = name + "." + member.getUniqueName();
                        }
                        j++;
                    }
                    name = query.columnAliases.getOrDefault(name, name);
                    columnHandlerList.add(
                        new CellColumnHandler(name));
                }
            }

            this.columnHandlers =
                columnHandlerList.toArray(
                    new ColumnHandler[columnHandlerList.size()]);
            this.empty = empty;
        }

        /**
         * The unique names of the members a query's COLUMNS axis lists, when that axis is a plain
         * set of members ({@code {[Measures].[a], [Measures].[b]}}); otherwise none, because the
         * columns of any other expression are not known until it is evaluated.
         */
        private static List<String> declaredColumnNames(Query query) {
            List<String> names = new ArrayList<String>();
            if (query == null || query.getAxes().length == 0) {
                return names;
            }
            mondrian.olap.Exp set = query.getAxes()[0].getSet();
            mondrian.olap.Exp[] items;
            if (set instanceof mondrian.mdx.ResolvedFunCall
                && "{}".equals(((mondrian.mdx.ResolvedFunCall) set).getFunName()))
            {
                items = ((mondrian.mdx.ResolvedFunCall) set).getArgs();
            } else {
                items = new mondrian.olap.Exp[] {set};
            }
            for (mondrian.olap.Exp item : items) {
                if (!(item instanceof mondrian.mdx.MemberExpr)) {
                    return new ArrayList<String>();
                }
                names.add(
                    ((mondrian.mdx.MemberExpr) item).getMember().getUniqueName());
            }
            return names;
        }

        public void metadata(SaxWriter writer) {
            writer.startElement(
                "xsd:schema",
                "xmlns:xsd", NS_XSD,
                "targetNamespace", NS_XMLA_ROWSET,
                "xmlns", NS_XMLA_ROWSET,
                "xmlns:xsi", NS_XSI,
                "xmlns:sql", NS_XML_SQL,
                "elementFormDefault", "qualified");

            { // <root>
                writer.startElement(
                    "xsd:element",
                    "name", "root");
                writer.startElement("xsd:complexType");
                writer.startElement("xsd:sequence");
                writer.element(
                    "xsd:element",
                    "maxOccurs", "unbounded",
                    "minOccurs", 0,
                    "name", "row",
                    "type", "row");
                writer.endElement(); // xsd:sequence
                writer.endElement(); // xsd:complexType
                writer.endElement(); // xsd:element name=root
            }

            { // xsd:simpleType name="uuid"
                writer.startElement(
                    "xsd:simpleType",
                    "name", "uuid");
                writer.startElement(
                    "xsd:restriction",
                    "base", XSD_STRING);
                writer.element(
                    "xsd:pattern",
                    "value", RowsetDefinition.UUID_PATTERN);
                writer.endElement(); // xsd:restriction
                writer.endElement(); // xsd:simpleType
            }

            { // xsd:complexType name="row"
                writer.startElement(
                    "xsd:complexType",
                    "name", "row");
                writer.startElement("xsd:sequence");
                for (ColumnHandler columnHandler : columnHandlers) {
                    columnHandler.metadata(writer);
                }
                writer.endElement(); // xsd:sequence
                writer.endElement(); // xsd:complexType
            }
            writer.endElement(); // xsd:schema
        }

        public void unparse(SaxWriter writer)
            throws SAXException, OlapException
        {
            if (empty) {
                return;
            }
            cellData(writer);
        }

        private void cellData(SaxWriter writer)
            throws SAXException, OlapException
        {
            cellOrdinal = 0;
            iterate(writer);
        }

        /**
         * Iterates over the resust writing tabular rows.
         *
         * @param writer Writer
         * @throws org.xml.sax.SAXException on error
         */
        private void iterate(SaxWriter writer)
            throws SAXException, OlapException
        {
            switch (axisCount) {
            case 0:
                // For MDX like: SELECT FROM Sales
                emitCell(writer, cellSet.getCell(posList));
                return;
            default:
//                throw new SAXException("Too many axes: " + axisCount);
                iterate(writer, axisCount - 1, 0);
                break;
            }
        }

        private void iterate(SaxWriter writer, int axis, final int xxx)
            throws OlapException
        {
            final List<Position> positions =
                cellSet.getAxes().get(axis).getPositions();
            int axisLength = axis == 0 ? 1 : positions.size();

            for (int i = 0; i < axisLength; i++) {
                final Position position = positions.get(i);
                int ho = xxx;
                final List<Member> members = position.getMembers();
                for (int j = 0;
                     j < members.size() && ho < this.members.length;
                     j++, ho++)
                {
                    this.members[ho] = position.getMembers().get(j);
                }

                ++cellOrdinal;
                Util.discard(cellOrdinal);

                if (axis >= 2) {
                    iterate(writer, axis - 1, ho);
                } else {
                    writer.startElement("row");// abrimos la fila
                    pos[axis] = i; // coordenadas: fila i
                    pos[0] = 0; // coordenadas (0,i): columna 0
                    for (ColumnHandler columnHandler : columnHandlers) {
                        if (columnHandler instanceof MemberColumnHandler) {
                            columnHandler.write(writer, null, this.members);
                        } else if (columnHandler instanceof CellColumnHandler) {
                            columnHandler.write(
                                writer, cellSet.getCell(posList), null);
                            pos[0]++;// next col.
                        }
                    }
                    writer.endElement(); // cerramos la fila
                }
            }
        }

        private void emitCell(SaxWriter writer, Cell cell)
            throws OlapException
        {
            ++cellOrdinal;
            Util.discard(cellOrdinal);

            // Ignore empty cells.
            final Object cellValue = cell.getValue();
            if (cellValue == null) {
                return;
            }

            writer.startElement("row");
            for (ColumnHandler columnHandler : columnHandlers) {
                columnHandler.write(writer, cell, members);
            }
            writer.endElement();
        }
    }

    private void executeDmvQuery(
            mondrian.xmla.impl.DmvXmlaRequest dmvXmlaRequest,
            XmlaResponse response,
            String rowsetName,
            List<String> columnNames,
            mondrian.olap.Exp whereExpression,
            Map<String, String> parameters)
            throws XmlaException
    {
        final RowsetDefinition rowsetDefinition =
                RowsetDefinition.valueOf(rowsetName);

        // The selected columns, in the order asked for; all of them for
        // SELECT * or no column list. A name the rowset does not have is an
        // error, as in Analysis Services, rather than a column left out.
        final RowsetDefinition.Column[] columns;
        if (columnNames == null || columnNames.isEmpty()) {
            columns = null;
        } else {
            columns = new RowsetDefinition.Column[columnNames.size()];
            for (int i = 0; i < columns.length; i++) {
                columns[i] = rowsetDefinition.findColumn(columnNames.get(i));
                if (columns[i] == null) {
                    throw new XmlaException(
                        CLIENT_FAULT_FC,
                        HSB_EXECUTE_QUERY_CODE,
                        HSB_EXECUTE_QUERY_FAULT_FS,
                        Util.newError(
                            "Column '" + columnNames.get(i)
                            + "' does not exist in $SYSTEM." + rowsetName));
                }
            }
        }

        Rowset rowset = rowsetDefinition.getRowset(dmvXmlaRequest, this);

        SaxWriter writer = response.getWriter();
        writer.startDocument();

        // A DMV query is sent as an Execute, so it is answered as one:
        // ExecuteResponse holding a tabular rowset, as Analysis Services does.
        // It used to be a DiscoverResponse with every column of the rowset,
        // which ADOMD.NET read but the Power BI Service rejected
        // (ServerError_QueryOptimization_FailedDeserializeSchema on its
        // scheduled cache refresh through the gateway).
        writer.startElement(
                "ExecuteResponse",
                "xmlns", NS_XMLA);
        writer.startElement("return");
        writer.startElement(
                "root",
                "xmlns", NS_XMLA_ROWSET,
                "xmlns:xsi", NS_XSI,
                "xmlns:xsd", NS_XSD,
                "xmlns:EX", NS_XMLA_EX);

        if (columns == null) {
            rowset.rowsetDefinition.writeRowsetXmlSchema(writer);
        } else {
            rowset.rowsetDefinition.writeRowsetXmlSchema(writer, columns);
        }

        try {
            //copied from rowset.unparse(response);

            final List<Rowset.Row> rows = new ArrayList<Rowset.Row>();
            rowset.populate(response, null, rows);
            final Comparator<Rowset.Row> comparator = rowsetDefinition.getComparator();
            if (comparator != null) {
                Collections.sort(rows, comparator);
            }
            writer.startSequence(null, "row");
            for (Rowset.Row row : rows) {
                if(isCompatable(row, whereExpression, parameters)) {
                    if (columns == null) {
                        rowset.emit(row, response);
                    } else {
                        rowset.emit(row, response, columns);
                    }
                }
            }
            writer.endSequence();

        } catch (XmlaException xex) {
            throw xex;
        } catch (Throwable t) {
            throw new XmlaException(
                    SERVER_FAULT_FC,
                    HSB_DISCOVER_UNPARSE_CODE,
                    HSB_DISCOVER_UNPARSE_FAULT_FS,
                    t);
        } finally {
            // keep the tags balanced, even if there's an error
            try {
                writer.endElement();
                writer.endElement();
                writer.endElement();
            } catch (Throwable e) {
                // Ignore any errors balancing the tags. The original exception
                // is more important.
            }
        }

        writer.endDocument();
    }

    private boolean isCompatable(Rowset.Row row, mondrian.olap.Exp exp, Map<String, String> parameters) {
        if(exp == null) {
            return true;
        }

        if(exp instanceof mondrian.mdx.UnresolvedFunCall) {
            mondrian.mdx.UnresolvedFunCall unresolvedFunCall = (mondrian.mdx.UnresolvedFunCall) exp;
            final String functionName = unresolvedFunCall.getFunName();

            Object o1, o2;
            boolean result;

            switch (functionName) {
                case "AND":
                    return isCompatable(row, unresolvedFunCall.getArgs()[0], parameters)
                            && isCompatable(row, unresolvedFunCall.getArgs()[1], parameters);
                case "OR":
                    return isCompatable(row, unresolvedFunCall.getArgs()[0], parameters)
                            || isCompatable(row, unresolvedFunCall.getArgs()[1], parameters);
                case "=":
                    o1 = getValue(row, unresolvedFunCall.getArgs()[0], parameters);
                    o2 = getValue(row, unresolvedFunCall.getArgs()[1], parameters);
                    result = (o1 == null && o2 == null)
                            ||
                            (o1 != null && o2 != null && o1.equals(o2));
                    return result;
                case "<>":
                    o1 = getValue(row, unresolvedFunCall.getArgs()[0], parameters);
                    o2 = getValue(row, unresolvedFunCall.getArgs()[1], parameters);
                    result = !((o1 == null && o2 == null)
                            ||
                            (o1 != null && o2 != null && o1.equals(o2)));
                    return result;
                default:
                    return true;
            }
        }
        else if (exp instanceof  mondrian.olap.Id) {
            Object value = getValue(row, exp, parameters);
            return value != null && value.equals("true");
        }

        return true;
    }

    private Object getValue(Rowset.Row row, mondrian.olap.Exp exp, Map<String, String> parameters) {
        if(exp instanceof  mondrian.olap.Id) {
            String columnName = ((mondrian.olap.Id.NameSegment)((mondrian.olap.Id)exp).getElement(0)).getName();

            if(columnName.startsWith("@")) {
                columnName = columnName.substring(1);
                Object value = null;
                if(parameters.containsKey(columnName)) {
                    value = parameters.get(columnName);
                }
                return value;
            }
            else {
                // DMV column names are case-insensitive (WHERE cube_source = 1).
                Object value = row.getIgnoreCase(columnName);
                if(value != null) { value = value.toString(); }
                return value;
            }
        }
        else if(exp instanceof  mondrian.olap.Literal) {
            Object value = ((mondrian.olap.Literal)exp).getValue();
            if(value != null) { value = value.toString(); }
            return value;
        }
        return null;
    }

    private void discover(XmlaRequest request, XmlaResponse response)
        throws XmlaException
    {
        final RowsetDefinition rowsetDefinition =
            RowsetDefinition.valueOf(request.getRequestType());
        Rowset rowset = rowsetDefinition.getRowset(request, this);

        Format format = getFormat(request, Format.Tabular);
        if (format != Format.Tabular) {
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_DISCOVER_FORMAT_CODE,
                HSB_DISCOVER_FORMAT_FAULT_FS,
                new UnsupportedOperationException(
                    "<Format>: only 'Tabular' allowed in Discover method "
                    + "type"));
        }
        final Content content = getContent(request);

        SaxWriter writer = response.getWriter();
        writer.startDocument();

        writer.startElement(
                "DiscoverResponse",
                "xmlns", NS_XMLA);
        writer.startElement("return");
        writer.startElement(
            "root",
            "xmlns", NS_XMLA_ROWSET,
            "xmlns:xsi", NS_XSI,
            "xmlns:xsd", NS_XSD,
            "xmlns:EX", NS_XMLA_EX);

        switch (content) {
        case Schema:
        case SchemaData:
            rowset.rowsetDefinition.writeRowsetXmlSchema(writer);
            break;
        }

        try {
            switch (content) {
            case Data:
            case SchemaData:
                rowset.unparse(response);
                break;
            }
        } catch (XmlaException xex) {
            throw xex;
        } catch (Throwable t) {
            throw new XmlaException(
                SERVER_FAULT_FC,
                HSB_DISCOVER_UNPARSE_CODE,
                HSB_DISCOVER_UNPARSE_FAULT_FS,
                t);
        } finally {
            // keep the tags balanced, even if there's an error
            try {
                writer.endElement();
                writer.endElement();
                writer.endElement();
            } catch (Throwable e) {
                // Ignore any errors balancing the tags. The original exception
                // is more important.
            }
        }

        writer.endDocument();
    }

    /**
     * Gets a Connection given a catalog (and implicitly the catalog's data
     * source) and the name of a user role.
     *
     * <p>If you want to pass in a role object, and you are making the call
     * within the same JVM (i.e. not RPC), register the role using
     * {@link mondrian.olap.MondrianServer#getLockBox()} and pass in the moniker
     * for the generated lock box entry. The server will retrieve the role from
     * the moniker.
     *
     * @param catalog Catalog name
     * @param schema Schema name
     * @param role User role name
     * @return Connection
     * @throws XmlaException If error occurs
     */
    protected OlapConnection getConnection(
        String catalog,
        String schema,
        final String role)
        throws XmlaException
    {
        return this.getConnection(
            catalog, schema, role,
            new Properties());
    }

    /**
     * Gets a Connection given a catalog (and implicitly the catalog's data
     * source) and the name of a user role.
     *
     * <p>If you want to pass in a role object, and you are making the call
     * within the same JVM (i.e. not RPC), register the role using
     * {@link mondrian.olap.MondrianServer#getLockBox()} and pass in the moniker
     * for the generated lock box entry. The server will retrieve the role from
     * the moniker.
     *
     * @param catalog Catalog name
     * @param schema Schema name
     * @param role User role name
     * @param props Properties to pass down to the native driver.
     * @return Connection
     * @throws XmlaException If error occurs
     */
    protected OlapConnection getConnection(
        String catalog,
        String schema,
        final String role,
        Properties props)
        throws XmlaException
    {
        try {
            return
                connectionFactory.getConnection(
                    catalog, schema, role, props);
        } catch (SecurityException e) {
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_ACCESS_DENIED_CODE,
                HSB_ACCESS_DENIED_FAULT_FS,
                e);
        } catch (SQLException e) {
            throw new XmlaException(
                CLIENT_FAULT_FC,
                HSB_CONNECTION_DATA_SOURCE_CODE,
                HSB_CONNECTION_DATA_SOURCE_FAULT_FS,
                e);
        }
    }

    private static class IntList extends AbstractList<Integer> {
        private final int[] ints;

        IntList(int[] ints) {
            this.ints = ints;
        }

        public Integer get(int index) {
            return ints[index];
        }

        public int size() {
            return ints.length;
        }
    }

    /**
     * Extra support for XMLA server. If a connection provides this interface,
     * the XMLA server will call methods in this interface instead of relying
     * on the core olap4j interface.
     *
     * <p>The {@link mondrian.xmla.XmlaHandler.XmlaExtraImpl} class provides
     * a default implementation that uses the olap4j interface exclusively.
     */
    public interface XmlaExtra {

        ResultSet executeDrillthrough(
            OlapStatement olapStatement,
            String mdx,
            boolean advanced,
            String tabFields,
            int[] rowCountSlot) throws SQLException;

        void setPreferList(OlapConnection connection);

        Date getSchemaLoadDate(Schema schema);

        int getLevelCardinality(Level level) throws OlapException;

        void getSchemaFunctionList(
            List<FunctionDefinition> funDefs,
            Schema schema,
            Util.Functor1<Boolean, String> functionFilter);

        int getHierarchyCardinality(Hierarchy hierarchy) throws OlapException;

        int getHierarchyStructure(Hierarchy hierarchy);

        boolean isHierarchyParentChild(Hierarchy hierarchy);

        /**
         * Whether a parent-child hierarchy is described by one level per depth
         * of its tree, [Employees].[Level 01] and so on. Engine .138.
         */
        default boolean hasDepthLevels(Hierarchy hierarchy) {
            return false;
        }

        int getMeasureAggregator(Member member);

        String getMeasureDisplayFolder(Member member);

        void checkMemberOrdinal(Member member) throws OlapException;

        /**
         * Returns whether we should return a cell property in the XMLA result.
         *
         * @param cellSet Cell set
         * @param cellProperty Cell property definition
         * @param evenEmpty Whether to return even if cell has no properties
         * @return Whether to return cell property in XMLA result
         */
        boolean shouldReturnCellProperty(
            CellSet cellSet,
            Property cellProperty,
            boolean evenEmpty);

        /**
         * Returns a list of names of roles in the given schema to which the
         * current user belongs.
         *
         * @param schema Schema
         * @return List of roles
         */
        List<String> getSchemaRoleNames(Schema schema);

        /**
         * Returns the unique ID of a schema.
         */
        String getSchemaId(Schema schema);

        String getCubeType(Cube cube);

        boolean isLevelUnique(Level level);

        /**
         * Returns the defined properties of a level. (Not including system
         * properties that every level has.)
         *
         * @param level Level
         * @return Defined properties
         */
        List<Property> getLevelProperties(Level level);

        boolean isPropertyInternal(Property property);

        /**
         * Returns a list of the data sources in this server. One element
         * per data source, each element a map whose keys are the XMLA fields
         * describing a data source: "DataSourceName", "DataSourceDescription",
         * "URL", etc. Unrecognized fields are ignored.
         *
         * @param connection Connection
         * @return List of data source definitions
         * @throws OlapException on error
         */
        List<Map<String, Object>> getDataSources(OlapConnection connection)
            throws OlapException;

        /**
         * Returns a map containing annotations on this element.
         *
         * @param element Element
         * @return Annotation map, never null
         */
        Map<String, Object> getAnnotationMap(MetadataElement element)
            throws SQLException;

        /**
         * Returns a boolean indicating if the specified
         * cell can be drilled on.
         */
        boolean canDrillThrough(Cell cell);

        /**
         * Returns the number of rows returned by a
         * drillthrough on the specified cell. Will also
         * return -1 if it cannot determine the cardinality.
         */
        int getDrillThroughCount(Cell cell);

        /**
         * Makes the connection send a command to the server
         * to flush all caches.
         */
        void flushSchemaCache(OlapConnection conn) throws OlapException;

        /**
         * Returns the key for a given member.
         */
        Object getMemberKey(Member m) throws OlapException;

        /**
         * Returns the ordering key for a given member.
         */
        Object getOrderKey(Member m) throws OlapException;

        /**
         * Returns the data type of the level's key.
         * 
         * @param level
         * @return String|Numeric|Integer|Boolean|Date|Time|Timestamp
         */
        default public String getLevelDataType( Level level ) {
          return null;
        }

        class FunctionDefinition {
            public final String functionName;
            public final String description;
            public final String parameterList;
            public final int returnType;
            public final int origin;
            public final String interfaceName;
            public final String caption;

            public FunctionDefinition(
                String functionName,
                String description,
                String parameterList,
                int returnType,
                int origin,
                String interfaceName,
                String caption)
            {
                this.functionName = functionName;
                this.description = description;
                this.parameterList = parameterList;
                this.returnType = returnType;
                this.origin = origin;
                this.interfaceName = interfaceName;
                this.caption = caption;
            }
        }
    }

    /**
     * Default implementation of {@link mondrian.xmla.XmlaHandler.XmlaExtra}.
     * Connections based on mondrian's olap4j driver can do better.
     */
    private static class XmlaExtraImpl implements XmlaExtra {
        public ResultSet executeDrillthrough(
            OlapStatement olapStatement,
            String mdx,
            boolean advanced,
            String tabFields,
            int[] rowCountSlot) throws SQLException
        {
            return olapStatement.executeQuery(mdx);
        }

        public void setPreferList(OlapConnection connection) {
            // ignore
        }

        public Date getSchemaLoadDate(Schema schema) {
            return new Date();
        }

        public int getLevelCardinality(Level level) {
            return level.getCardinality();
        }

        public void getSchemaFunctionList(
            List<FunctionDefinition> funDefs,
            Schema schema,
            Util.Functor1<Boolean, String> functionFilter)
        {
            // no function definitions
        }

        public int getHierarchyCardinality(Hierarchy hierarchy) {
            int cardinality = 0;
            for (Level level : hierarchy.getLevels()) {
                cardinality += level.getCardinality();
            }
            return cardinality;
        }

        public int getHierarchyStructure(Hierarchy hierarchy) {
            return 0;
        }

        public boolean isHierarchyParentChild(Hierarchy hierarchy) {
            return false;
        }

        public int getMeasureAggregator(Member member) {
            return RowsetDefinition.MdschemaMeasuresRowset
                .MDMEASURE_AGGR_UNKNOWN;
        }

        public String getMeasureDisplayFolder(Member member) {
            return "";
        }

        public void checkMemberOrdinal(Member member) {
            // nothing to do
        }

        public boolean shouldReturnCellProperty(
            CellSet cellSet, Property cellProperty, boolean evenEmpty)
        {
            return true;
        }

        public List<String> getSchemaRoleNames(Schema schema) {
            return Collections.emptyList();
        }

        public String getSchemaId(Schema schema) {
            return schema.getName();
        }

        public String getCubeType(Cube cube) {
            return RowsetDefinition.MdschemaCubesRowset.MD_CUBTYPE_CUBE;
        }

        public boolean isLevelUnique(Level level) {
            return false;
        }

        public List<Property> getLevelProperties(Level level) {
            return level.getProperties();
        }

        public boolean isPropertyInternal(Property property) {
            return
                property instanceof Property.StandardMemberProperty
                && ((Property.StandardMemberProperty) property).isInternal()
                || property instanceof Property.StandardCellProperty
                && ((Property.StandardCellProperty) property).isInternal();
        }

        public List<Map<String, Object>> getDataSources(
            OlapConnection connection) throws OlapException
        {
            Database olapDb = connection.getOlapDatabase();
            final String modes = createCsv(olapDb.getAuthenticationModes());
            final String providerTypes = createCsv(olapDb.getProviderTypes());
            return Collections.singletonList(
                Olap4jUtil.mapOf(
                    "DataSourceName", (Object) olapDb.getName(),
                    "DataSourceDescription", olapDb.getDescription(),
                    "URL", olapDb.getURL(),
                    "DataSourceInfo", olapDb.getDataSourceInfo(),
                    "ProviderName", olapDb.getProviderName(),
                    "ProviderType", providerTypes,
                    "AuthenticationMode", modes));
        }

        public Map<String, Object> getAnnotationMap(MetadataElement element) {
            return Collections.emptyMap();
        }

        public boolean canDrillThrough(Cell cell) {
            return false;
        }

        public int getDrillThroughCount(Cell cell) {
            return -1;
        }

        public void flushSchemaCache(OlapConnection conn) {
            // no op.
        }

        public Object getMemberKey(Member m) throws OlapException {
            return
                m.getPropertyValue(
                    Property.StandardMemberProperty.MEMBER_KEY);
        }

        public Object getOrderKey(Member m) throws OlapException {
            return m.getOrdinal();
        }
    }

    private static String createCsv(Iterable<? extends Object> iterable) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Object o : iterable) {
            if (!first) {
                sb.append(',');
            }
            sb.append(o);
            first = false;
        }
        return sb.toString();
    }

    /**
     * Creates an olap4j connection for responding to XMLA requests.
     *
     * <p>A typical implementation will probably just use a
     * {@link javax.sql.DataSource} or a connect string, but it is important
     * that the connection is assigned to the correct catalog, schema and role
     * consistent with the client's XMLA context.
     */
    public interface ConnectionFactory {
        /**
         * Creates a connection.
         *
         * <p>The implementation passes the properties to the underlying driver.
         *
         * @param catalog The name of the catalog to use.
         * @param schema The name of the schema to use.
         * @param roleName The name of the role to use, or NULL.
         * @param props Properties to be passed to the underlying native driver.
         * @return An OlapConnection object.
         * @throws SQLException on error
         */
        OlapConnection getConnection(
            String catalog,
            String schema,
            String roleName,
            Properties props)
            throws SQLException;

        /**
         * Returns a map of property name-value pairs with which to populate
         * the response to the DISCOVER_DATASOURCES request.
         *
         * <p>Properties correspond to the columns of that request:
         * ""DataSourceName", et cetera.</p>
         *
         * <p>Returns null if there is no pre-configured response; in
         * which case, the driver will have to connect to get a response.</p>
         *
         * @return Column names and values for the DISCOVER_DATASOURCES
         * response
         */
        Map<String, Object> getPreConfiguredDiscoverDatasourcesResponse();
    }
}

// End XmlaHandler.java
