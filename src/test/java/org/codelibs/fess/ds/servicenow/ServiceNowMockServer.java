/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.servicenow;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A local HTTP server standing in for the OAuth token endpoint and the Table API of ServiceNow. Like
 * ServiceNow it applies the limit before the access control, counts the rows of the query in
 * {@code X-Total-Count} and ignores a query term which names no field.
 */
public class ServiceNowMockServer {

    /** One canned response. */
    public record Response(int status, String body, Map<String, String> headers) {
    }

    /** One received request; {@code params} are decoded. */
    public record Request(String method, String path, Map<String, String> params, String authorization, String body) {
    }

    private static final Pattern TERM = Pattern.compile("([a-z0-9_]+)(=|IN)(.*)");

    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final Map<String, List<Map<String, String>>> tables = new HashMap<>();

    private final Map<String, Deque<Response>> overrides = new HashMap<>();

    private final Set<String> hidden = new HashSet<>();

    private final Set<String> validTokens = new HashSet<>();

    private final List<Request> requests = new ArrayList<>();

    private boolean countHidden = true;

    private boolean ignoreConditions;

    private boolean omitTotal;

    private int issuedTokens;

    private HttpServer server;

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getRawPath();
        final String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        final Map<String, String> params = new LinkedHashMap<>();
        final String query = exchange.getRequestURI().getRawQuery();
        if (query != null) {
            for (final String param : query.split("&")) {
                final String[] pair = param.split("=", 2);
                params.put(pair[0], URLDecoder.decode(pair.length > 1 ? pair[1] : "", StandardCharsets.UTF_8));
            }
        }
        final String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        final Response response;
        synchronized (this) {
            requests.add(new Request(exchange.getRequestMethod(), path, params, authorization, body));
            response = respond(path, params, authorization);
        }
        response.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
        if (!response.headers().containsKey("Content-Type")) {
            exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        }
        final byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(response.status(), bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Response respond(final String path, final Map<String, String> params, final String authorization) {
        final Deque<Response> queue = overrides.get(path);
        if (queue != null) {
            final Response response = queue.size() > 1 ? queue.poll() : queue.peek();
            // null lets this request through to the tables
            if (response != null && response.status() != 0) {
                return response;
            }
        }
        if ("/oauth_token.do".equals(path)) {
            final String token = "token-" + ++issuedTokens;
            validTokens.add(token);
            return ok("{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":1799}");
        }
        if (authorization == null || !validTokens.contains(authorization.replaceFirst("^Bearer ", ""))) {
            return new Response(401, error("User Not Authenticated"), Map.of());
        }
        final String name = path.substring("/api/now/table/".length());
        final List<Map<String, String>> table = tables.get(name);
        if (table == null) {
            return new Response(400, error("Invalid table " + name), Map.of());
        }
        final List<Map<String, String>> rows = new ArrayList<>(table);
        for (final String term : params.getOrDefault("sysparm_query", "").split("\\^")) {
            final Matcher matcher = TERM.matcher(term);
            if (!ignoreConditions && matcher.matches() && rows.stream().anyMatch(row -> row.containsKey(matcher.group(1)))) {
                final List<String> values =
                        "IN".equals(matcher.group(2)) ? Arrays.asList(matcher.group(3).split(",")) : List.of(matcher.group(3));
                rows.removeIf(row -> !values.contains(row.get(matcher.group(1))));
            }
        }
        rows.sort(Comparator.comparing((Map<String, String> row) -> row.getOrDefault("sys_id", "")));
        final int offset = Integer.parseInt(params.getOrDefault("sysparm_offset", "0"));
        final int limit = Integer.parseInt(params.getOrDefault("sysparm_limit", "10000"));
        final long total = rows.stream().filter(row -> countHidden || !hidden.contains(row.get("sys_id"))).count();
        final List<String> fields = Arrays.asList(params.get("sysparm_fields").split(","));
        final List<Map<String, String>> result = new ArrayList<>();
        for (final Map<String, String> row : rows.subList(Math.min(offset, rows.size()), Math.min(offset + limit, rows.size()))) {
            if (!hidden.contains(row.get("sys_id"))) {
                final Map<String, String> selected = new LinkedHashMap<>();
                fields.stream().filter(row::containsKey).forEach(field -> selected.put(field, row.get(field)));
                result.add(selected);
            }
        }
        final Map<String, String> headers = new HashMap<>();
        if (!omitTotal) {
            headers.put("X-Total-Count", Long.toString(total));
        }
        if (offset + limit < rows.size()) {
            headers.put("Link", "<" + url() + path + "?sysparm_offset=0>;rel=\"first\",<" + url() + path + "?sysparm_offset="
                    + (offset + limit) + ">;rel=\"next\"");
        }
        return new Response(200, json(Map.of("result", result)), headers);
    }

    private static String json(final Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String error(final String message) {
        return "{\"error\":{\"message\":\"" + message + "\",\"detail\":null},\"status\":\"failure\"}";
    }

    /** Adds rows to a table, which is created when it does not exist. */
    @SafeVarargs
    public final synchronized void add(final String table, final Map<String, String>... rows) {
        tables.computeIfAbsent(table, key -> new ArrayList<>()).addAll(Arrays.asList(rows));
    }

    /** Creates an empty table, or empties it. */
    public synchronized void clear(final String table) {
        tables.put(table, new ArrayList<>());
    }

    /** Removes a table, as when the plugin which has it is not active. */
    public synchronized void drop(final String table) {
        tables.remove(table);
    }

    /** Hides a row as an access control of ServiceNow does. */
    public synchronized void hide(final String sysId) {
        hidden.add(sysId);
    }

    public synchronized void setCountHidden(final boolean countHidden) {
        this.countHidden = countHidden;
    }

    public synchronized void ignoreConditions() {
        ignoreConditions = true;
    }

    public synchronized void omitTotal() {
        omitTotal = true;
    }

    /** Lets every token issued so far expire. */
    public synchronized void expireTokens() {
        validTokens.clear();
    }

    /** Answers a path with the responses in order, the last one repeated. {@link #pass()} serves the tables. */
    public synchronized void on(final String path, final Response... responses) {
        overrides.put(path, new ArrayDeque<>(Arrays.asList(responses)));
    }

    public static Response ok(final String body) {
        return new Response(200, body, Map.of());
    }

    public static Response pass() {
        return new Response(0, "", Map.of());
    }

    public static Response status(final int status, final Map<String, String> headers) {
        return new Response(status, "", headers);
    }

    public synchronized List<Request> requests() {
        return new ArrayList<>(requests);
    }

    public List<Request> requests(final String table) {
        return requests().stream().filter(r -> r.path().equals("/api/now/table/" + table)).toList();
    }

    /** A sys_id made from a short name. */
    public static String id(final String name) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(name.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Map<String, String> row(final String... keyValues) {
        final Map<String, String> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put(keyValues[i], keyValues[i + 1]);
        }
        return row;
    }
}
