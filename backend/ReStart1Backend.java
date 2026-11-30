import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class ReStartBackend {

    private static final int PORT = 8080;
    private static final Path DB_FILE = Path.of("restart_db.json");

    // Stores raw JSON profile payloads keyed by NRIC
    private static final Map<String, String> profilesByNric = new ConcurrentHashMap<>();
    // Stores JSON array of help tickets
    private static volatile String helpTicketsJson = "[]";
    // Stores JSON array of lost & found items
    private static volatile String lostFoundJson = "[]";

    public static void main(String[] args) throws IOException {
        loadDatabase();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);

        // Health check endpoint
        server.createContext("/api/health", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            sendJson(exchange, 200, "{\"status\":\"ok\",\"app\":\"ReStart, together.\"}");
        });

        // Profile endpoint: GET /api/profile?nric=... and POST /api/profile
        server.createContext("/api/profile", exchange -> {
            addCorsHeaders(exchange);
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            if ("GET".equalsIgnoreCase(method)) {
                String nric = getQueryParam(exchange.getRequestURI().getRawQuery(), "nric");
                if (nric == null || nric.isBlank()) {
                    sendJson(exchange, 400, "{\"error\":\"Missing nric\"}");
                    return;
                }
                String profile = profilesByNric.getOrDefault(nric.trim(), "{}");
                sendJson(exchange, 200, profile);
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readBody(exchange);
                String nric = extractSimpleJsonField(body, "nric");
                if (nric == null || nric.isBlank()) {
                    sendJson(exchange, 400, "{\"error\":\"NRIC is required\"}");
                    return;
                }
                profilesByNric.put(nric.trim(), body);
                saveDatabase();
                sendJson(exchange, 200, "{\"message\":\"Profile saved\",\"nric\":\"" + escapeJson(nric.trim()) + "\"}");
            } else {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            }
        });

        // HelpNow tickets endpoint: GET & POST /api/help-tickets
        server.createContext("/api/help-tickets", exchange -> {
            addCorsHeaders(exchange);
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                sendJson(exchange, 200, helpTicketsJson);
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readBody(exchange);
                helpTicketsJson = appendToJsonArray(helpTicketsJson, body);
                saveDatabase();
                sendJson(exchange, 201, "{\"message\":\"Help ticket dispatched\"}");
            } else {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            }
        });

        // Lost & Found endpoint: GET & POST /api/lost-found
        server.createContext("/api/lost-found", exchange -> {
            addCorsHeaders(exchange);
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                sendJson(exchange, 200, lostFoundJson);
            } else if ("POST".equalsIgnoreCase(method)) {
                String body = readBody(exchange);
                lostFoundJson = appendToJsonArray(lostFoundJson, body);
                saveDatabase();
                sendJson(exchange, 201, "{\"message\":\"Lost item recorded\"}");
            } else {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
            }
        });

        server.setExecutor(null);
        server.start();
        System.out.println("ReStart Java Backend running at http://localhost:" + PORT);
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String getQueryParam(String query, String key) {
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && parts[0].equals(key)) {
                return java.net.URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    // Simple string extractor for top-level JSON fields like "nric":"990101-14-5566"
    private static String extractSimpleJsonField(String json, String fieldName) {
        String pattern = "\"" + fieldName + "\"";
        int idx = json.indexOf(pattern);
        if (idx == -1) return null;
        int colon = json.indexOf(":", idx + pattern.length());
        if (colon == -1) return null;
        int firstQuote = json.indexOf("\"", colon + 1);
        if (firstQuote == -1) return null;
        int secondQuote = json.indexOf("\"", firstQuote + 1);
        if (secondQuote == -1) return null;
        return json.substring(firstQuote + 1, secondQuote);
    }

    private static String appendToJsonArray(String existingArray, String newItemJson) {
        String trimmed = existingArray == null ? "[]" : existingArray.trim();
        if (trimmed.equals("[]") || trimmed.isEmpty()) {
            return "[" + newItemJson.trim() + "]";
        }
        return trimmed.substring(0, trimmed.length() - 1) + "," + newItemJson.trim() + "]";
    }

    private static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void saveDatabase() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"profiles\": {");
            boolean first = true;
            for (Map.Entry<String, String> entry : profilesByNric.entrySet()) {
                if (!first) sb.append(",");
                sb.append("\n    \"").append(escapeJson(entry.getKey())).append("\": ").append(entry.getValue());
                first = false;
            }
            sb.append("\n  },\n  \"helpTickets\": ").append(helpTicketsJson);
            sb.append(",\n  \"lostFound\": ").append(lostFoundJson);
            sb.append("\n}");
            Files.writeString(DB_FILE, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("Failed to save DB: " + e.getMessage());
        }
    }

    private static void loadDatabase() {
        if (!Files.exists(DB_FILE)) return;
        try {
            String content = Files.readString(DB_FILE, StandardCharsets.UTF_8);
            int ticketsIdx = content.indexOf("\"helpTickets\":");
            int lostIdx = content.indexOf("\"lostFound\":");
            if (ticketsIdx != -1 && lostIdx != -1) {
                int arrStart = content.indexOf("[", ticketsIdx);
                int arrEnd = content.lastIndexOf("]", lostIdx);
                if (arrStart != -1 && arrEnd != -1 && arrEnd > arrStart) {
                    helpTicketsJson = content.substring(arrStart, arrEnd + 1);
                }
            }
            if (lostIdx != -1) {
                int arrStart = content.indexOf("[", lostIdx);
                int arrEnd = content.lastIndexOf("]");
                if (arrStart != -1 && arrEnd != -1 && arrEnd > arrStart) {
                    lostFoundJson = content.substring(arrStart, arrEnd + 1);
                }
            }
        } catch (IOException e) {
            System.err.println("Could not load existing DB: " + e.getMessage());
        }
    }
}
