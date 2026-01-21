package com.ibm.zosconnect.cics;

import com.ibm.cics.server.CommAreaHolder;
import com.ibm.cics.server.Task;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The API has been produced using a target COBOL API, thus the COMMAREA
 * will contain concatenated byte strings in the form:
 *
 *      01 UPDATE-BOOK-REQ.
 *         03 XTITLE     PIC X(32) USAGE DISPLAY.
 *         03 STORE      PIC X(32) USAGE DISPLAY.
 *         03 PUBLISHER  PIC X(32) USAGE DISPLAY.
 *         03 JSON-REQ   PIC X(3200) USAGE DISPLAY.
 *
 * This Java program will unpack the parameters and then the passed
 * JSON body which can be parsed.
 *
 * The body contains title, suggestedPrice(float), description (all required) in
 * JSON form.
 *
 * A response will be built in the COMMAREA again in a COBOL form:
 *
 *      01 UPDATE-BOOK-RESP.
 *         03 XSECTION  PIC X(32)   USAGE DISPLAY VALUE SPACES.
 *         03 JSON-RESP PIC X(3200) USAGE DISPLAY VALUE SPACES.
 *
 * Where the XSECTION will resolve to a response HTTP header and JSON-RESP
 * will be the JSON response string which contains title, store, and
 * description (all required).
 *
 * This program is called from z/OS Connect zosassset on connection cicsJava.
 */
public class BookstoreUpdateProgram {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(CommAreaHolder cah) {
        Task task = Task.getTask();

        try {
            byte[] ca = cah.getValue();
            if (ca == null || ca.length == 0) {
                task.getOut().println("Empty COMMAREA.");
                return;
            }

            // Decode COMMAREA bytes using region CCSID (EBCDIC-safe)
            final String ccsid = System.getProperty("com.ibm.cics.jvmserver.local.ccsid", "Cp1047");
            List<String> inbound = decodeCommarea(ca, ccsid);

            if (inbound.size() != 4) {
                task.getOut().println("Too few parameters (" + inbound.size() + ")");
                return;
            }

            String title     = inbound.get(0);
            String store     = inbound.get(1);
            String publisher = inbound.get(2);
            String json      = inbound.get(3);
            task.getOut().println("Inbound Title: " + title);
            task.getOut().println("Inbound Store: " + store);
            task.getOut().println("Inbound Publisher: " + publisher);
            task.getOut().println("Inbound JSON: " + json);

            // Parse into a generic Map (explicit generic for Java 11 clarity)
            Map<String, Object> root = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {});

            // Extract fields, supporting both nested envelope and flat style
            Request req = Request.from(root);

            // Validate per OpenAPI
            validate(req);

            // "Update" book logic: derive a section header
            String section = determineSection(publisher, req.getSuggestedPrice());
            task.getOut().println("Outbound Section: " + section);

            // Encode Section as 32 EBCDIC bytes
            byte[] outBytes = section.getBytes(Charset.forName(ccsid));
            int sectionLen = Math.min(outBytes.length, 32);
            System.arraycopy(outBytes, 0, ca, 0, sectionLen);

            // space-fill remainder to avoid stale data
            for (int i = sectionLen; i < 32; i++) {
                ca[i] = 0x20;
            }

            // Build response body per OpenAPI
            Map<String, Object> response = Map.of(
                "title", req.getTitle(),
                "store", store,
                "description", req.getDescription()
            );

            String outJson = MAPPER.writeValueAsString(response);
            task.getOut().println("Outbound JSON: " + outJson);

            // Encode to COMMAREA (respect original length)
            outBytes = outJson.getBytes(Charset.forName(ccsid));
            if (outBytes.length > ca.length) {
                // Truncate if too long; Place after Section header value
                System.arraycopy(outBytes, 0, ca, 32, ca.length);
                task.getOut().println("Warning: response truncated to fit COMMAREA. Consider channels.");
            } else {
                // Place after Section header value
                System.arraycopy(outBytes, 0, ca, 32, outBytes.length);

                // space-fill remainder to avoid stale data
                for (int i = outBytes.length + 32 ; i < ca.length; i++) {
                    ca[i] = 0x20;
                }
            }
        } catch (ValidationException ve) {
            task.getOut().println("Validation error: " + ve.getMessage());
            // Optionally return an error JSON back to caller
            writeErrorJson(cah, ve.getMessage());
        } catch (Exception e) {
            task.getOut().println("Unexpected error: " + e.getMessage());
            task.abend("JSON"); // Align with site standards
        }
    }

    // --- Helpers ---

    /*
     * Extracts the parameters and JSON body from the COMMAREA bytes.
     *
     *      01 UPDATE-BOOK-REQ.
     *         03 XTITLE     PIC X(32)   USAGE DISPLAY.  (offset 0..31)
     *         03 STORE      PIC X(32)   USAGE DISPLAY.  (offset 32..63)
     *         03 PUBLISHER  PIC X(32)   USAGE DISPLAY.  (offset 64..95)
     *         03 JSON-REQ   PIC X(3200) USAGE DISPLAY.  (offset 96..3295)
     */
    private static List<String> decodeCommarea(byte[] ca, String ccsid) {
        ArrayList<String> parameters = new ArrayList<>();

        // Title (32 bytes)
        byte[] paramBytes = Arrays.copyOfRange(ca, 0, 32);
        String s = new String(paramBytes, Charset.forName(ccsid)).trim();
        parameters.add(s);

        // Store (32 bytes)
        paramBytes = Arrays.copyOfRange(ca, 32, 64);
        s = new String(paramBytes, Charset.forName(ccsid)).trim();
        parameters.add(s);

        // Publisher (32 bytes)
        paramBytes = Arrays.copyOfRange(ca, 64, 96);
        s = new String(paramBytes, Charset.forName(ccsid)).trim();
        parameters.add(s);

        // JSON Request Body (3200 bytes)
        int jsonEnd = Math.min(ca.length, 96 + 3200);
        paramBytes = Arrays.copyOfRange(ca, 96, jsonEnd);
        s = new String(paramBytes, Charset.forName(ccsid)).trim();
        parameters.add(s);

        return parameters;
    }

    private static void validate(Request r) {
        // Required body fields
        require("title", r.getTitle());
        require("description", r.getDescription());
        if (r.getSuggestedPrice() == null) {
            throw new ValidationException("suggestedPrice is required");
        }
    }

    private static void require(String name, Object v) {
        if (v == null || (v instanceof String && ((String) v).trim().isEmpty())) {
            throw new ValidationException(name + " is required");
        }
    }

    private static String determineSection(String publisher, Double price) {
        // Simple rule-of-thumb:
        // - price < 10.00 -> "Bargain"
        // - publisher contains "Press" -> "New Releases"
        // - otherwise -> "General"
        if (price != null && price < 10.0) {
            return "Bargain";
        }

        if (publisher != null && publisher.toLowerCase().contains("press")) {
            return "New Releases";
        }

        return "General";
    }

    private static void writeErrorJson(CommAreaHolder cah, String message) {
        try {
            final String ccsid = System.getProperty("com.ibm.cics.jvmserver.local.ccsid", "Cp1047");
            Map<String, Object> err = Map.of(
                "error", Map.of("message", message)
            );
            String json = MAPPER.writeValueAsString(err);
            byte[] ca = cah.getValue();
            byte[] out = json.getBytes(Charset.forName(ccsid));
            int len = Math.min(out.length, ca.length);
            System.arraycopy(out, 0, ca, 0, len);
            for (int i = len; i < ca.length; i++) ca[i] = 0;
        } catch (Exception ignored) { /* best-effort */ }
    }

    // --- Java 11-compatible Request model (Could use Java 17 record) ---

    static final class Request {
        private final String title;
        private final Double suggestedPrice;
        private final String description;

        Request(String title, Double suggestedPrice, String description) {
            this.title = title;
            this.suggestedPrice = suggestedPrice;
            this.description = description;
        }

        public String getTitle() { return title; }
        public Double getSuggestedPrice() { return suggestedPrice; }
        public String getDescription() { return description; }

        @SuppressWarnings("unchecked")
        static Request from(Map<String, Object> root) {
            String title = str(root, "title", root, "title");
            Double suggestedPrice = dbl(root, root);
            String description = str(root, "description", root, "description");
            return new Request(title, suggestedPrice, description);
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> asMap(Object o) {
            if (o instanceof Map) {
                return (Map<String, Object>) o;
            }
            return Map.of();
        }

        private static String str(Map<String, Object> m, String key,
                                  Map<String, Object> fallbackM, String fallbackKey) {
            Object v = m.containsKey(key) ? m.get(key) : fallbackM.get(fallbackKey);
            return (v instanceof String) ? (String) v : null;
        }

        private static Double dbl(Map<String, Object> m, Map<String, Object> fallbackM) {
            Object v = m.containsKey("suggestedPrice") ? m.get("suggestedPrice") : fallbackM.get("suggestedPrice");
            if (v instanceof Number) {
                return ((Number) v).doubleValue();
            }
            if (v instanceof String && !((String) v).isBlank()) {
                try {
                    return Double.parseDouble((String) v);
                } catch (NumberFormatException ignored) {}
            }
            return null;
        }
    }

    static class ValidationException extends RuntimeException {
        ValidationException(String m) { super(m); }
    }
}
