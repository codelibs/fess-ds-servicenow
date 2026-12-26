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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.Constants;
import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.exception.CrawlingAccessException;
import org.codelibs.fess.ds.AbstractDataStore;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreCrawlingException;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsAction;
import org.codelibs.fess.helper.CrawlerStatsHelper.StatsKeyObject;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Indexes the published articles of ServiceNow knowledge bases. The users who may see them are offered
 * to the crawl script as {@code servicenow.roles}.
 *
 * <p>
 * Every run is a full crawl. When anything cannot be read, {@code storeData} throws, so Fess keeps the
 * documents of the previous crawls instead of removing what was not read. What cannot be evaluated
 * outside ServiceNow is left out with a warning instead, which removes its earlier copies.
 * </p>
 */
public class ServiceNowDataStore extends AbstractDataStore {

    private static final Logger logger = LogManager.getLogger(ServiceNowDataStore.class);

    /** Comma-separated IDs of knowledge bases; empty means every active one. */
    protected static final String KNOWLEDGE_BASES_PARAM = "knowledge_bases";
    /** The ServiceNow field which names a user of Fess: {@code user_name} or {@code email}. */
    protected static final String USER_NAME_PARAM = "user_name";
    /** Permissions added to every document. */
    protected static final String DEFAULT_PERMISSIONS_PARAM = "default_permissions";
    /** Permissions of the documents which are open to everyone in ServiceNow. */
    protected static final String PUBLIC_PERMISSIONS_PARAM = "public_permissions";

    private static final String KEEP_EXPIRES_DOCS_PARAM = "keep_expires_docs";

    /** The script value which holds the roles; the readers are looked up only when a script refers to it. */
    private static final String ROLES_VALUE = "servicenow.roles";

    private static final String EXTRACTOR_NAME = "tikaExtractor";

    private static final String GLOBAL_DOMAIN = "global";

    private static final String BLOCK_LINK_TABLE = "m2m_kb_knowledge_to_block";

    private static final String BLOCK_CLASS = "kb_knowledge_block";

    private static final int ARTICLE_PAGE_SIZE = 100;

    private static final int PAGE_SIZE = 1000;

    private static final List<String> ARTICLE_FIELDS = List.of("number", "short_description", "text", "wiki", "article_type",
            "kb_knowledge_base", "workflow_state", "active", "valid_to", "language", "sys_created_on", "sys_updated_on", "sys_class_name");

    private static final List<String> ARTICLE_PERMISSION_FIELDS =
            List.of("roles", "can_read_user_criteria", "cannot_read_user_criteria", "sys_domain");

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    /**
     * Default constructor.
     */
    public ServiceNowDataStore() {
        super();
    }

    @Override
    protected String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public void store(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams initParamMap) {
        // The roles are part of the document ID, so a revoked user would keep the old documents until they expire.
        if (usesRoles(config.getHandlerScriptMap()) && !config.getHandlerParameterMap().containsKey(KEEP_EXPIRES_DOCS_PARAM)) {
            initParamMap.put(KEEP_EXPIRES_DOCS_PARAM, Constants.FALSE);
        }
        super.store(config, callback, initParamMap);
    }

    /** The settings of one crawl. */
    private record Settings(boolean useRoles, ServiceNowReaders.UserName userName, List<String> defaultRoles, List<String> publicRoles,
            List<String> knowledgeBases) {
    }

    /** What storing a document needs. */
    private record Crawl(DataConfig dataConfig, IndexUpdateCallback callback, DataStoreParams paramMap, Map<String, String> scriptMap,
            Map<String, Object> defaultDataMap, ServiceNowClient client, Settings settings, ServiceNowReaders readers,
            Set<String> articlesWithBlocks, List<String> unindexed, List<String> unreadable) {
    }

    /** Who sees the articles with one combination of criteria, or why they are left out. */
    private record Audience(List<String> roles, String skip) {
    }

    @Override
    protected void storeData(final DataConfig dataConfig, final IndexUpdateCallback callback, final DataStoreParams paramMap,
            final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
        final Settings settings = readSettings(paramMap, usesRoles(scriptMap));
        if (settings.useRoles()) {
            warnIfGuestRoles(settings, defaultDataMap);
        }
        final ServiceNowClient client = createClient(paramMap);
        client.setAlive(() -> alive);

        final Map<String, JsonNode> knowledgeBases = readKnowledgeBases(client, settings);
        final Crawl crawl = new Crawl(dataConfig, callback, paramMap, scriptMap, defaultDataMap, client, settings,
                settings.useRoles() ? new ServiceNowReaders(client, settings.userName()) : null,
                settings.useRoles() ? readArticlesWithBlocks(client) : Set.of(), new ArrayList<>(), new ArrayList<>());

        final List<String> failed = new ArrayList<>();
        for (final String id : settings.knowledgeBases().isEmpty() ? List.copyOf(knowledgeBases.keySet()) : settings.knowledgeBases()) {
            checkAlive();
            try {
                final JsonNode knowledgeBase = knowledgeBases.get(id);
                if (knowledgeBase == null) {
                    throw new DataStoreException("ServiceNow returns no such active knowledge base.");
                }
                crawlKnowledgeBase(crawl, knowledgeBase);
            } catch (final DataStoreException e) {
                checkAlive();
                logger.warn("Failed to crawl the knowledge base {}.", id, e);
                ComponentUtil.getComponent(FailureUrlService.class)
                        .store(dataConfig, e.getClass().getCanonicalName(), client.getUrl() + "/kb_knowledge_base.do?sys_id=" + id, e);
                failed.add(id + " (" + e.getMessage() + ")");
            }
        }
        if (!crawl.unreadable().isEmpty()) {
            logger.warn(
                    "{} articles are not indexed because nobody can be named as their reader, for example {}. Articles which are "
                            + "open to everyone in ServiceNow need {}.",
                    crawl.unreadable().size(), crawl.unreadable().get(0), PUBLIC_PERMISSIONS_PARAM);
        }
        if (!failed.isEmpty()) {
            // returning normally would let Fess remove the documents which were not read
            throw new DataStoreException("Failed to crawl " + String.join(", ", failed));
        }
        if (!crawl.unindexed().isEmpty()) {
            // and their previous copies with them
            throw new DataStoreException(
                    crawl.unindexed().size() + " documents could not be indexed, for example " + crawl.unindexed().get(0));
        }
    }

    /**
     * Creates the ServiceNow client.
     *
     * @param paramMap the parameters
     * @return the client
     */
    protected ServiceNowClient createClient(final DataStoreParams paramMap) {
        return new ServiceNowClient(paramMap);
    }

    private static boolean usesRoles(final Map<String, String> scriptMap) {
        return scriptMap.values().stream().anyMatch(value -> value != null && value.contains(ROLES_VALUE));
    }

    private static void warnIfGuestRoles(final Settings settings, final Map<String, Object> defaultDataMap) {
        final Set<String> guestRoles = new LinkedHashSet<>(settings.defaultRoles());
        guestRoles.addAll(getConfigRoles(defaultDataMap));
        guestRoles.retainAll(ComponentUtil.getFessConfig().getSearchGuestRoleList());
        if (!guestRoles.isEmpty()) {
            logger.warn("{} holds the guest role(s) {}, so anonymous searches find every document. Remove "
                    + "{role}guest from the Permissions of the crawl config (and from {}) to restrict the documents to their readers "
                    + "in ServiceNow.", ROLES_VALUE, guestRoles, DEFAULT_PERMISSIONS_PARAM);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> getConfigRoles(final Map<String, Object> defaultDataMap) {
        return defaultDataMap.get(ComponentUtil.getFessConfig().getIndexFieldRole()) instanceof final List<?> roles ? (List<String>) roles
                : List.of();
    }

    private void checkAlive() {
        if (!alive) {
            throw new DataStoreException("The ServiceNow crawl was stopped.");
        }
    }

    private static Map<String, JsonNode> readKnowledgeBases(final ServiceNowClient client, final Settings settings) {
        final List<String> fields = new ArrayList<>(List.of("title", "active"));
        if (settings.useRoles()) {
            fields.add("sys_domain");
        }
        final String query = settings.knowledgeBases().isEmpty() ? "active=true"
                : "sys_idIN" + String.join(",", settings.knowledgeBases()) + "^active=true";
        final Map<String, JsonNode> knowledgeBases = new LinkedHashMap<>();
        client.list("kb_knowledge_base", query, fields, PAGE_SIZE)
                .stream()
                .filter(record -> "true".equals(record.path("active").asText()))
                .forEach(record -> knowledgeBases.put(record.path("sys_id").asText(), record));
        if (knowledgeBases.isEmpty() && settings.knowledgeBases().isEmpty()) {
            throw new DataStoreException("ServiceNow returns no knowledge base to the integration user.");
        }
        return knowledgeBases;
    }

    /** The articles which embed, or have embedded, a knowledge block. */
    private static Set<String> readArticlesWithBlocks(final ServiceNowClient client) {
        final Set<String> articles = new HashSet<>();
        try {
            // without a condition, so that an unknown field name cannot pass for no blocks
            for (final JsonNode link : client.list(BLOCK_LINK_TABLE, "", List.of("knowledge"), PAGE_SIZE)) {
                final String article = link.path("knowledge").asText();
                if (article.isEmpty()) {
                    throw new DataStoreException("ServiceNow did not return the knowledge of a record of " + BLOCK_LINK_TABLE + ".");
                }
                articles.add(article);
            }
        } catch (final ServiceNowApiException e) {
            // the table is there only when knowledge blocks are active
            if (e.getStatus() != 400 || !e.getMessage().contains("Invalid table")) {
                throw e;
            }
        }
        return articles;
    }

    private void crawlKnowledgeBase(final Crawl crawl, final JsonNode knowledgeBase) {
        final String id = knowledgeBase.path("sys_id").asText();
        ServiceNowReaders.Rules rules = null;
        final Map<List<String>, Audience> audiences = new HashMap<>();
        if (crawl.settings().useRoles()) {
            if (!GLOBAL_DOMAIN.equals(knowledgeBase.path("sys_domain").asText())) {
                logger.warn("Skipping the knowledge base {}: it belongs to a domain.", id);
                return;
            }
            // first, so that no document is stored when the readers are unknown
            rules = crawl.readers().ofKnowledgeBase(id);
            if (rules.unsupported() != null) {
                logger.warn("Skipping the knowledge base {}: {}.", id, rules.unsupported());
                return;
            }
        }
        logger.info("Crawling the knowledge base {}.", id);
        final List<String> fields = new ArrayList<>(ARTICLE_FIELDS);
        if (crawl.settings().useRoles()) {
            fields.addAll(ARTICLE_PERMISSION_FIELDS);
        }
        final ServiceNowReaders.Rules knowledgeBaseRules = rules;
        final String today = LocalDate.now(ZoneOffset.UTC).toString();
        crawl.client()
                .forEachPage("kb_knowledge", "workflow_state=published^active=true^kb_knowledge_base=" + id, fields, ARTICLE_PAGE_SIZE,
                        articles -> {
                            for (final JsonNode article : articles) {
                                checkAlive();
                                if (isCurrent(article, id, today)) {
                                    crawlArticle(crawl, knowledgeBase, knowledgeBaseRules, audiences, article);
                                }
                            }
                        });
    }

    /** Checks the query again, because ServiceNow ignores a condition on a field it does not know. */
    private static boolean isCurrent(final JsonNode article, final String knowledgeBaseId, final String today) {
        final String validTo = article.path("valid_to").asText();
        return knowledgeBaseId.equals(article.path("kb_knowledge_base").asText())
                && "published".equals(article.path("workflow_state").asText()) && "true".equals(article.path("active").asText())
                // knowledge blocks are records of the same table, but not articles
                && !BLOCK_CLASS.equals(article.path("sys_class_name").asText())
                // ServiceNow hides an article without a date from search
                && !validTo.isEmpty() && validTo.compareTo(today) >= 0;
    }

    private void crawlArticle(final Crawl crawl, final JsonNode knowledgeBase, final ServiceNowReaders.Rules knowledgeBaseRules,
            final Map<List<String>, Audience> audiences, final JsonNode article) {
        final String id = article.path("sys_id").asText();
        List<String> roles = List.of();
        if (crawl.settings().useRoles()) {
            final Audience audience;
            if (!GLOBAL_DOMAIN.equals(article.path("sys_domain").asText())) {
                audience = new Audience(List.of(), "it belongs to a domain");
            } else if (!article.path("roles").asText().isBlank()) {
                audience = new Audience(List.of(), "it is restricted to roles");
            } else if (crawl.articlesWithBlocks().contains(id)) {
                audience = new Audience(List.of(), "it has knowledge blocks");
            } else {
                audience = audiences.computeIfAbsent(
                        List.of(article.path("can_read_user_criteria").asText(), article.path("cannot_read_user_criteria").asText()),
                        key -> toAudience(crawl, knowledgeBaseRules,
                                crawl.readers().evaluate(ServiceNowReaders.split(key.get(0)), ServiceNowReaders.split(key.get(1)))));
            }
            if (audience.skip() != null) {
                logger.warn("Skipping the article {}: {}.", id, audience.skip());
                return;
            }
            if (audience.roles().isEmpty()) {
                crawl.unreadable().add(id);
                return;
            }
            final Set<String> all = new LinkedHashSet<>(audience.roles());
            all.addAll(getConfigRoles(crawl.defaultDataMap()));
            roles = List.copyOf(all);
        }
        store(crawl, knowledgeBase, article, roles);
    }

    /** The roles of the readers in ServiceNow and of those the settings add. */
    private static Audience toAudience(final Crawl crawl, final ServiceNowReaders.Rules knowledgeBaseRules,
            final ServiceNowReaders.Rules articleRules) {
        if (articleRules.unsupported() != null) {
            return new Audience(List.of(), articleRules.unsupported());
        }
        final Set<String> roles = new LinkedHashSet<>();
        if (knowledgeBaseRules.allow() == null && articleRules.allow() == null) {
            // open to everyone; "everyone but" cannot be said with the roles of users
            if (knowledgeBaseRules.denied() || articleRules.denied()) {
                return new Audience(List.of(), "it is open to everyone but those a criterion denies");
            }
            roles.addAll(crawl.settings().publicRoles());
        } else {
            final Set<String> readers =
                    new HashSet<>(knowledgeBaseRules.allow() != null ? knowledgeBaseRules.allow() : articleRules.allow());
            if (articleRules.allow() != null) {
                readers.retainAll(articleRules.allow());
            }
            readers.removeAll(knowledgeBaseRules.deny());
            readers.removeAll(articleRules.deny());
            roles.addAll(crawl.readers().toRoles(readers));
        }
        roles.addAll(crawl.settings().defaultRoles());
        return new Audience(List.copyOf(roles), null);
    }

    private void store(final Crawl crawl, final JsonNode knowledgeBase, final JsonNode article, final List<String> roles) {
        final CrawlerStatsHelper crawlerStatsHelper = ComponentUtil.getCrawlerStatsHelper();
        final String url = crawl.client().getUrl() + "/kb_view.do?sys_kb_id=" + article.path("sys_id").asText();
        final StatsKeyObject statsKey = new StatsKeyObject(url);
        final Map<String, Object> dataMap = new HashMap<>(crawl.defaultDataMap());
        try {
            crawlerStatsHelper.begin(statsKey);
            final Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("url", url);
            fields.put("title", article.path("short_description").asText());
            fields.put("content", getContent(article));
            fields.put("number", article.path("number").asText());
            fields.put("knowledge_base", knowledgeBase.path("title").asText());
            fields.put("language", article.path("language").asText());
            fields.put("created", toDateTime(article.path("sys_created_on").asText()));
            fields.put("updated", toDateTime(article.path("sys_updated_on").asText()));
            fields.put("valid_to", toDate(article.path("valid_to").asText()));
            if (crawl.settings().useRoles()) {
                fields.put("roles", new ArrayList<>(roles));
            }
            final Map<String, Object> resultMap = new LinkedHashMap<>(crawl.paramMap().asMap());
            resultMap.computeIfPresent(ServiceNowClient.CLIENT_SECRET_PARAM, (k, v) -> null);
            resultMap.put("servicenow", fields);
            crawlerStatsHelper.record(statsKey, StatsAction.PREPARED);

            final String scriptType = getScriptType(crawl.paramMap());
            for (final Map.Entry<String, String> entry : crawl.scriptMap().entrySet()) {
                final Object value = convertValue(scriptType, entry.getValue(), resultMap);
                if (value != null) {
                    dataMap.put(entry.getKey(), value);
                }
            }
            crawlerStatsHelper.record(statsKey, StatsAction.EVALUATED);
            crawl.callback().store(crawl.paramMap(), dataMap);
            crawlerStatsHelper.record(statsKey, StatsAction.FINISHED);
        } catch (final CrawlingAccessException e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            final Throwable cause = e instanceof DataStoreCrawlingException && e.getCause() != null ? e.getCause() : e;
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), cause.getClass().getCanonicalName(), url, cause);
            crawlerStatsHelper.record(statsKey, StatsAction.ACCESS_EXCEPTION);
        } catch (final DataStoreException e) {
            throw e;
        } catch (final Exception e) {
            crawl.unindexed().add(url);
            logger.warn("Failed to index {}.", url, e);
            ComponentUtil.getComponent(FailureUrlService.class).store(crawl.dataConfig(), e.getClass().getCanonicalName(), url, e);
            crawlerStatsHelper.record(statsKey, StatsAction.EXCEPTION);
        } finally {
            crawlerStatsHelper.done(statsKey);
        }
        final long readInterval = getReadInterval(crawl.paramMap());
        if (readInterval > 0) {
            sleep(readInterval);
        }
    }

    /** The wiki text as it is written, or the text of the HTML body. */
    private static String getContent(final JsonNode article) throws IOException {
        if ("wiki".equals(article.path("article_type").asText())) {
            return article.path("wiki").asText();
        }
        final String html = article.path("text").asText();
        if (html.isBlank()) {
            return StringUtil.EMPTY;
        }
        // the body is a fragment, whose type and encoding could not be detected from it
        final String document = "<html><head><meta charset=\"UTF-8\"></head><body>" + html + "</body></html>";
        try (InputStream in = new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8))) {
            return ComponentUtil.getExtractorFactory()
                    .builder(in, null)
                    .mimeType("text/html")
                    .extractorName(EXTRACTOR_NAME)
                    .extract()
                    .getContent();
        }
    }

    private Settings readSettings(final DataStoreParams paramMap, final boolean useRoles) {
        final List<String> knowledgeBases = split(paramMap.getAsString(KNOWLEDGE_BASES_PARAM)).stream()
                .map(value -> value.toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        for (final String knowledgeBase : knowledgeBases) {
            if (!knowledgeBase.matches("[0-9a-f]{32}")) {
                throw new DataStoreException(KNOWLEDGE_BASES_PARAM + " takes the sys_id values of knowledge bases: " + knowledgeBase);
            }
        }
        ServiceNowReaders.UserName userName = null;
        if (useRoles) {
            final String value = paramMap.getAsString(USER_NAME_PARAM, StringUtil.EMPTY).trim();
            userName = Arrays.stream(ServiceNowReaders.UserName.values())
                    .filter(v -> v.name().equalsIgnoreCase(value))
                    .findFirst()
                    .orElseThrow(() -> new DataStoreException(USER_NAME_PARAM + " is required when a script uses " + ROLES_VALUE
                            + ": user_name or email, whichever names your Fess users."));
        }
        return new Settings(useRoles, userName, toPermissions(paramMap, DEFAULT_PERMISSIONS_PARAM),
                toPermissions(paramMap, PUBLIC_PERMISSIONS_PARAM), knowledgeBases);
    }

    private static List<String> toPermissions(final DataStoreParams paramMap, final String name) {
        final PermissionHelper permissionHelper = ComponentUtil.getPermissionHelper();
        return split(paramMap.getAsString(name)).stream().map(permission -> {
            final String role = permissionHelper.encode(permission);
            if (StringUtil.isBlank(role)) {
                throw new DataStoreException(name + " has an entry which is not a permission: " + permission);
            }
            return role;
        }).toList();
    }

    private static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).distinct().toList();
    }

    private static Date toDateTime(final String value) {
        try {
            return value.isEmpty() ? null : Date.from(LocalDateTime.parse(value, DATE_TIME).toInstant(ZoneOffset.UTC));
        } catch (final DateTimeParseException e) {
            logger.debug("Not a timestamp: {}", value, e);
            return null;
        }
    }

    private static Date toDate(final String value) {
        try {
            return Date.from(LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (final DateTimeParseException e) {
            logger.debug("Not a date: {}", value, e);
            return null;
        }
    }
}
