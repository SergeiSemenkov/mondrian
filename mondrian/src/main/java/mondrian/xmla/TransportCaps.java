/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 *
 * Copyright (c) 2026 Sergei Semenkov.  All rights reserved.
 */

package mondrian.xmla;

/**
 * The content type negotiation of XML/A over HTTP, [MS-SSAS] 2.1.2 and 3.2.3.
 * Both sides send the header in every message, with five flags: NEGO (the
 * negotiation is complete), REQ_SX, REQ_XPRESS, RESP_SX and RESP_XPRESS
 * (binary XML and compression, of requests and of answers).
 *
 * <p>Of these this server offers RESP_XPRESS, when
 * {@code mondrian.xmla.CompressResponses} is on. The first answer, to a
 * request with NEGO off, is always text. The server keeps no state between
 * requests.</p>
 */
public final class TransportCaps {

    public static final String HEADER = "X-Transport-Caps-Negotiation-Flags";
    public static final String XPRESS_CONTENT_TYPE = "application/xml+xpress";

    /** On an answer: it is compressed. */
    public static final String COMPRESSED = "1,0,0,0,1";
    /** On the first answer: it is text, the next ones will be compressed. */
    static final String WILL_COMPRESS = "0,0,0,0,1";
    static final String TEXT = "1,0,0,0,0";
    static final String FIRST_TEXT = "0,0,0,0,0";

    private TransportCaps() {
    }

    /**
     * The flags for the answer to a request.
     *
     * @param requestFlags the request's header
     * @return null for a request without the header, or with one that cannot
     *   be read: it is answered as if there were no negotiation
     */
    public static String answer(String requestFlags) {
        if (requestFlags == null) {
            return null;
        }
        final String[] flags = requestFlags.split(",", -1);
        if (flags.length != 5) {
            return null;
        }
        for (int i = 0; i < flags.length; i++) {
            flags[i] = flags[i].trim();
            if (!flags[i].equals("0") && !flags[i].equals("1")) {
                return null;
            }
        }
        final boolean negotiated = flags[0].equals("1");
        final boolean xpress = flags[4].equals("1");
        return negotiated
            ? (xpress ? COMPRESSED : TEXT)
            : (xpress ? WILL_COMPRESS : FIRST_TEXT);
    }
}

// End TransportCaps.java
