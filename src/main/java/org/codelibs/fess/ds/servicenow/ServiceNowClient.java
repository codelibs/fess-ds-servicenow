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
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.codelibs.core.lang.StringUtil;
import org.codelibs.curl.Curl;
import org.codelibs.curl.CurlException;
import org.codelibs.curl.CurlRequest;
import org.codelibs.curl.CurlResponse;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A client of the ServiceNow Table API: authentication with OAuth client credentials, paging and
 * retries. Every failure is a {@link DataStoreException}.
 *
 * <p>
 * ServiceNow applies the limit of a request before its access controls, so a short or even empty page
 * is not the end of a listing, and a listing can lack rows without any error. A listing is therefore
 * read up to {@code X-Total-Count}, and it fails when it holds fewer records than that.
 * </p>
 */
public class ServiceNowClient {

    /** The URL of the instance. */
    protected static final String URL_PARAM = "url";
    /** The client ID of the OAuth entry. */
    protected static final String CLIENT_ID_PARAM = "client_id";
    /** The client secret of the OAuth entry. */
    protected static final String CLIENT_SECRET_PARAM = "client_secret";
    /** How often a failed request is repeated. */
    protected static final String MAX_RETRY_COUNT_PARAM = "max_retry_count";
    /** The connection timeout in milliseconds. */
    protected static final String CONNECTION_TIMEOUT_PARAM = "connection_timeout";
    /** The read timeout in milliseconds. */
    protected static final String READ_TIMEOUT_PARAM = "read_timeout";

    private static final String USER_AGENT = "fess-ds-servicenow";

    private static final long MAX_RETRY_WAIT_MILLIS = 600_000L;

    private static final ObjectMapper objectMapper = new ObjectMapper();

    /** A response which is not to be retried; {@code body} is {@code null} when it is not JSON. */
    private record Reply(int status, JsonNode body, String total, boolean next) {
    }

    private final String url;
    private final String clientId;
    private final String clientSecret;
    private final int maxRetryCount;
    private final int connectionTimeout;
    private final int readTimeout;

    private String token;

    private BooleanSupplier alive = () -> true;

    /**
     * Creates a client from the data store parameters. No request is sent.
     *
     * @param paramMap the parameters
     */
    public ServiceNowClient(final DataStoreParams paramMap) {
        url = paramMap.getAsString(URL_PARAM, StringUtil.EMPTY).trim().replaceAll("/+$", "");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new DataStoreException(URL_PARAM + " must be the http or https URL of the ServiceNow instance.");
        }
        clientId = getRequired(paramMap, CLIENT_ID_PARAM);
        clientSecret = getRequired(paramMap, CLIENT_SECRET_PARAM);
        maxRetryCount = getNumber(paramMap, MAX_RETRY_COUNT_PARAM, 3);
        connectionTimeout = getNumber(paramMap, CONNECTION_TIMEOUT_PARAM, 10000);
        readTimeout = getNumber(paramMap, READ_TIMEOUT_PARAM, 30000);
    }

    /**
     * Sets the check which ends a crawl between requests and during a wait.
     *
     * @param alive returns {@code false} once the crawl is stopped
     */
    public void setAlive(final BooleanSupplier alive) {
        this.alive = alive;
    }

    /**
     * Returns the URL of the instance.
     *
     * @return the URL without a trailing slash
     */
    public String getUrl() {
        return url;
    }

    /**
     * Reads every record of a table which matches a query.
     *
     * @param table the table
     * @param query the encoded query, or an empty string for every record
     * @param fields the fields to read, which every record must have
     * @param pageSize the number of records of one request
     * @return the records
     */
    public List<JsonNode> list(final String table, final String query, final List<String> fields, final int pageSize) {
        final List<JsonNode> records = new ArrayList<>();
        forEachPage(table, query, fields, pageSize, records::addAll);
        return records;
    }

    /**
     * Reads every record of a table which matches a query, page by page. Whether records are missing is
     * known only at the end.
     *
     * @param table the table
     * @param query the encoded query, or an empty string for every record
     * @param fields the fields to read besides {@code sys_id}, which every record must have
     * @param pageSize the number of records of one request
     * @param consumer receives the records of each page
     */
    public void forEachPage(final String table, final String query, final List<String> fields, final int pageSize,
            final Consumer<List<JsonNode>> consumer) {
        final List<String> requested = new ArrayList<>(fields);
        requested.add("sys_id");
        final String base = "/api/now/table/" + table + "?sysparm_query="
                + URLEncoder.encode(query.isEmpty() ? "ORDERBYsys_id" : query + "^ORDERBYsys_id", StandardCharsets.UTF_8)
                + "&sysparm_fields=" + String.join(",", requested) + "&sysparm_exclude_reference_link=true&sysparm_limit=" + pageSize
                + "&sysparm_offset=";
        final Set<String> ids = new HashSet<>();
        long total = 0;
        long offset = 0;
        while (true) {
            checkAlive();
            final Reply reply = get(base + offset, table);
            final JsonNode result = reply.body() == null ? null : reply.body().path("result");
            if (result == null || !result.isArray() || reply.total() == null || !reply.total().matches("\\d{1,18}")) {
                throw new ServiceNowApiException(0, "ServiceNow did not return a list with its total for " + table + ".", null);
            }
            total = Math.max(total, Long.parseLong(reply.total()));
            final List<JsonNode> page = new ArrayList<>();
            for (final JsonNode record : result) {
                for (final String field : requested) {
                    // a field which is hidden or does not exist could hide a restriction
                    if (!record.path(field).isTextual()) {
                        throw new DataStoreException("ServiceNow did not return the field " + field + " of " + table + ".");
                    }
                }
                if (ids.add(record.path("sys_id").asText())) {
                    page.add(record);
                }
            }
            consumer.accept(page);
            offset += pageSize;
            if (offset >= total && !reply.next()) {
                break;
            }
        }
        if (ids.size() < total) {
            throw new ServiceNowApiException(200, "ServiceNow returned " + ids.size() + " of " + total + " records of " + table
                    + ": the integration user cannot read all of them, or they changed while they were read.", null);
        }
    }

    private Reply get(final String path, final String table) {
        boolean renewed = false;
        while (true) {
            if (token == null) {
                token = requestToken();
            }
            final Reply reply = send(() -> {
                final CurlRequest request = Curl.get(url + path);
                request.header("Authorization", "Bearer " + token);
                return request;
            }, table);
            if (reply.status() >= 200 && reply.status() < 300) {
                return reply;
            }
            if (reply.status() == 401 && !renewed) {
                renewed = true;
                token = null;
                continue;
            }
            final String detail = reply.body() == null ? "" : reply.body().path("error").path("message").asText("");
            throw new ServiceNowApiException(reply.status(),
                    "ServiceNow returned HTTP " + reply.status() + " for " + table + (detail.isEmpty() ? "." : ": " + detail), null);
        }
    }

    private String requestToken() {
        final String form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);
        final Reply reply = send(() -> {
            final CurlRequest request = Curl.post(url + "/oauth_token.do");
            request.header("Content-Type", "application/x-www-form-urlencoded");
            request.body(form);
            return request;
        }, "the access token");
        final String value =
                reply.status() == 200 && reply.body() != null ? reply.body().path("access_token").asText("") : StringUtil.EMPTY;
        if (value.isEmpty()) {
            throw new ServiceNowApiException(reply.status(), "ServiceNow gave no access token (HTTP " + reply.status() + "). Check "
                    + CLIENT_ID_PARAM + ", " + CLIENT_SECRET_PARAM + " and that the client credentials grant is enabled.", null);
        }
        return value;
    }

    /** Sends a request, repeating it while it is throttled or fails on the server or network side. */
    private Reply send(final Supplier<CurlRequest> requests, final String name) {
        int retries = 0;
        while (true) {
            final CurlRequest request = requests.get()
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .timeout(connectionTimeout, readTimeout);
            // a redirect would carry the credentials to wherever it points
            request.onConnect((req, con) -> con.setInstanceFollowRedirects(false));
            int status = 0;
            long retryAfter = 0;
            Throwable cause = null;
            try (CurlResponse response = request.execute()) {
                status = response.getHttpStatusCode();
                if (status >= 200 && status < 300) {
                    try (InputStream in = response.getContentAsStream()) {
                        return new Reply(status, objectMapper.readTree(in), response.getHeaderValue("x-total-count"),
                                Arrays.stream(response.getHeaderValues("link")).anyMatch(link -> link.contains("rel=\"next\"")));
                    }
                }
                if (status != 429 && status < 500) {
                    return new Reply(status, readError(response), null, false);
                }
                final String value = response.getHeaderValue("retry-after");
                if (value != null && value.matches("\\d{1,9}")) {
                    retryAfter = Math.min(Long.parseLong(value) * 1000L, MAX_RETRY_WAIT_MILLIS);
                }
            } catch (final CurlException | IOException e) {
                cause = e;
            }
            if (retries >= maxRetryCount) {
                throw new ServiceNowApiException(status, "Failed to read " + name
                        + (cause == null ? ": HTTP " + status : " (" + cause.getClass().getSimpleName() + ")") + ".", cause);
            }
            sleep(retryAfter > 0 ? retryAfter : 1000L << Math.min(retries, 6));
            checkAlive();
            retries++;
        }
    }

    private static JsonNode readError(final CurlResponse response) {
        try (InputStream in = response.getContentAsStream()) {
            return objectMapper.readTree(in);
        } catch (final CurlException | IOException e) {
            // the status alone says what happened
            return null;
        }
    }

    private void checkAlive() {
        if (!alive.getAsBoolean()) {
            throw new DataStoreException("The ServiceNow crawl was stopped.");
        }
    }

    /**
     * Sleeps, waking early when the crawl is stopped.
     *
     * @param millis how long to sleep
     */
    protected void sleep(final long millis) {
        final long end = System.currentTimeMillis() + millis;
        long remaining = millis;
        while (remaining > 0 && alive.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(remaining, 1000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataStoreException("Interrupted while waiting for ServiceNow.", e);
            }
            remaining = end - System.currentTimeMillis();
        }
    }

    private static String getRequired(final DataStoreParams paramMap, final String name) {
        final String value = paramMap.getAsString(name, StringUtil.EMPTY).trim();
        if (value.isEmpty()) {
            throw new DataStoreException(name + " is required.");
        }
        return value;
    }

    private static int getNumber(final DataStoreParams paramMap, final String name, final int defaultValue) {
        final String value = paramMap.getAsString(name, StringUtil.EMPTY).trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (!value.matches("\\d{1,9}")) {
            throw new DataStoreException(name + " is not a number: " + value);
        }
        return Integer.parseInt(value);
    }
}
