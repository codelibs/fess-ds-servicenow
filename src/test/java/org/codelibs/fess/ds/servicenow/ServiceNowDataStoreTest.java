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

import static org.codelibs.fess.ds.servicenow.ServiceNowMockServer.id;
import static org.codelibs.fess.ds.servicenow.ServiceNowMockServer.ok;
import static org.codelibs.fess.ds.servicenow.ServiceNowMockServer.pass;
import static org.codelibs.fess.ds.servicenow.ServiceNowMockServer.row;
import static org.codelibs.fess.ds.servicenow.ServiceNowMockServer.status;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.crawler.container.StandardCrawlerContainer;
import org.codelibs.fess.crawler.extractor.ExtractorFactory;
import org.codelibs.fess.crawler.extractor.impl.TikaExtractor;
import org.codelibs.fess.crawler.helper.impl.MimeTypeHelperImpl;
import org.codelibs.fess.ds.callback.IndexUpdateCallback;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.CrawlingInfoHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.script.ScriptEngineFactory;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

public class ServiceNowDataStoreTest extends UnitDsTestCase {

    private static final String ROLE = "role";

    private static final String SECRET = "test-client-secret";

    private static final String PROPERTY = "glide.knowman.block_access_with_no_user_criteria";

    private static final String CAN_READ = "kb_uc_can_read_mtom";

    private static final String CANNOT_READ = "kb_uc_cannot_read_mtom";

    private static final String CANNOT_CONTRIBUTE = "kb_uc_cannot_contribute_mtom";

    private static final String BLOCKS = "m2m_kb_knowledge_to_block";

    private ServiceNowMockServer server;

    private ServiceNowDataStore dataStore;

    private final List<String> failures = new ArrayList<>();

    private final List<Long> sleeps = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    private int sequence;

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new ServiceNowMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new CrawlingInfoHelper() {
            @Override
            public Date getDocumentExpires(final CrawlingConfig config) {
                return null;
            }
        }, "crawlingInfoHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failures.add(url);
                e.printStackTrace();
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
        final StandardCrawlerContainer crawlerContainer = new StandardCrawlerContainer().singleton("tikaExtractor", TikaExtractor.class)
                .singleton("mimeTypeHelper", MimeTypeHelperImpl.class)
                .singleton("contentLengthHelper", org.codelibs.fess.crawler.helper.ContentLengthHelper.class)
                .singleton("extractorFactory", ExtractorFactory.class);
        ComponentUtil.register(crawlerContainer.getComponent("extractorFactory"), "extractorFactory");
        final ScriptEngineFactory scriptEngineFactory = new ScriptEngineFactory();
        scriptEngineFactory.add("groovy", (template, resultMap) -> {
            if ("boom".equals(template)) {
                throw new IllegalStateException("the script failed");
            }
            Object value = resultMap;
            for (final String part : template.split("\\.")) {
                if (!(value instanceof Map)) {
                    return null;
                }
                value = ((Map<?, ?>) value).get(part);
            }
            return value;
        });
        ComponentUtil.register(scriptEngineFactory, "scriptEngineFactory");

        dataStore = new ServiceNowDataStore() {
            @Override
            protected ServiceNowClient createClient(final DataStoreParams paramMap) {
                return new ServiceNowClient(paramMap) {
                    @Override
                    protected void sleep(final long millis) {
                        sleeps.add(millis);
                    }
                };
            }
        };

        for (final String table : List.of("kb_knowledge_base", "kb_knowledge", CAN_READ, CANNOT_READ, CANNOT_CONTRIBUTE, "user_criteria",
                "sys_properties", "sys_user", "sys_user_grmember", "sys_user_has_role", "sys_user_role", "sys_user_group", BLOCKS)) {
            server.clear(table);
        }
    }

    @Override
    protected void tearDown(final TestInfo testInfo) throws Exception {
        try {
            server.stop();
        } finally {
            super.tearDown(testInfo);
        }
    }

    // ===== fixtures =====

    private void knowledgeBase(final String name, final String... overrides) {
        server.add("kb_knowledge_base",
                with(row("sys_id", id(name), "title", "KB " + name, "active", "true", "sys_domain", "global"), overrides));
    }

    private void article(final String name, final String kb, final String... overrides) {
        server.add("kb_knowledge",
                with(row("sys_id", id(name), "number", "KB" + ++sequence, "short_description", "title " + name, "text",
                        "<p>text of <b>" + name + "</b></p>", "wiki", "", "article_type", "text", "kb_knowledge_base", id(kb),
                        "workflow_state", "published", "active", "true", "valid_to", "2100-01-01", "roles", "", "can_read_user_criteria",
                        "", "cannot_read_user_criteria", "", "sys_domain", "global", "language", "en", "sys_created_on",
                        "2026-01-01 01:02:03", "sys_updated_on", "2026-02-03 04:05:06", "sys_class_name", "kb_knowledge"), overrides));
    }

    private void user(final String name, final String... overrides) {
        server.add("sys_user",
                with(row("sys_id", id(name), "user_name", name, "email", name + "@Example.com", "active", "true", "locked_out", "false"),
                        overrides));
    }

    private void group(final String name, final String parent, final String... overrides) {
        server.add("sys_user_group",
                with(row("sys_id", id(name), "parent", parent.isEmpty() ? "" : id(parent), "active", "true"), overrides));
    }

    private void members(final String group, final String... users) {
        for (final String user : users) {
            server.add("sys_user_grmember", row("sys_id", id(group + "+" + user), "group", id(group), "user", id(user)));
        }
    }

    private void role(final String name, final boolean elevated, final String... users) {
        server.add("sys_user_role", row("sys_id", id(name), "elevated_privilege", Boolean.toString(elevated)));
        for (final String user : users) {
            server.add("sys_user_has_role", row("sys_id", id(name + "+" + user), "role", id(name), "user", id(user)));
        }
    }

    /** A user criterion; the values of the fields are fixture names, joined with a comma. */
    private void criteria(final String name, final String... overrides) {
        final Map<String, String> row = row("sys_id", id(name), "active", "true", "user", "", "group", "", "role", "", "company", "",
                "location", "", "department", "", "advanced", "false", "script", "", "match_all", "false");
        for (int i = 0; i < overrides.length; i += 2) {
            row.put(overrides[i], switch (overrides[i]) {
            case "user", "group", "role", "company", "location", "department" -> ids(overrides[i + 1]);
            default -> overrides[i + 1];
            });
        }
        server.add("user_criteria", row);
    }

    private void kbCriteria(final String table, final String kb, final String... names) {
        for (final String name : names) {
            server.add(table, row("sys_id", id(table + kb + name), "kb_knowledge_base", id(kb), "user_criteria", id(name)));
        }
    }

    private static String ids(final String names) {
        return names.isEmpty() ? "" : Arrays.stream(names.split(",")).map(ServiceNowMockServer::id).collect(Collectors.joining(","));
    }

    private static Map<String, String> with(final Map<String, String> row, final String... overrides) {
        for (int i = 0; i < overrides.length; i += 2) {
            row.put(overrides[i], overrides[i + 1]);
        }
        return row;
    }

    private void blockAccess(final String value) {
        server.clear("sys_properties");
        server.add("sys_properties", row("sys_id", id("property"), "name", PROPERTY, "value", value));
    }

    /** Alice, bob and carol, and the KB "kb" which alice and bob can read, holding the article "a". */
    private void defaultFixture() {
        knowledgeBase("kb");
        user("alice");
        user("bob");
        user("carol");
        criteria("readers", "user", "alice,bob");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");
    }

    private DataStoreParams params(final String... keyValues) {
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("url", server.url());
        paramMap.put("client_id", "test-client");
        paramMap.put("client_secret", SECRET);
        paramMap.put("user_name", "user_name");
        for (int i = 0; i < keyValues.length; i += 2) {
            paramMap.put(keyValues[i], keyValues[i + 1]);
        }
        return paramMap;
    }

    private void crawl(final String... keyValues) {
        crawl(params(keyValues), "servicenow.roles", "Rconfig");
    }

    /** Crawls with a {@code role} script, or without one when it is null, and with a Permissions field. */
    private void crawl(final DataStoreParams paramMap, final String roleScript, final String... permissions) {
        final Map<String, String> scriptMap = new LinkedHashMap<>();
        if (roleScript != null) {
            scriptMap.put(ROLE, roleScript);
        }
        for (final String field : List.of("url", "title", "content", "number", "knowledge_base", "language", "created", "updated",
                "valid_to")) {
            scriptMap.put(field, "servicenow." + field);
        }
        scriptMap.put("secret", "client_secret");
        final Map<String, Object> defaultDataMap = new HashMap<>();
        defaultDataMap.put(ROLE, List.of(permissions));
        dataStore.storeData(new DataConfig(), callback, paramMap, scriptMap, defaultDataMap);
    }

    private String fails(final String... keyValues) {
        return assertThrows(DataStoreException.class, () -> crawl(keyValues)).getMessage();
    }

    private List<String> indexed() {
        return callback.getDataMaps().stream().map(map -> map.get("title").toString().substring("title ".length())).sorted().toList();
    }

    private Map<String, Object> doc(final String name) {
        return callback.getDataMaps()
                .stream()
                .filter(map -> map.get("url").toString().endsWith("=" + id(name)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no document " + name + " in " + callback.getDataMaps()));
    }

    /** The roles of the users of a document; the Permissions field, Rconfig, is left out. */
    @SuppressWarnings("unchecked")
    private List<String> roles(final String name) {
        return ((List<String>) doc(name).get(ROLE)).stream().filter(role -> !"Rconfig".equals(role)).sorted().toList();
    }

    private List<String> warnings(final Runnable runnable) {
        final TestLogAppender appender = TestLogAppender.attachTo(ServiceNowDataStore.class);
        try {
            runnable.run();
            return appender.warnings();
        } finally {
            appender.detach();
        }
    }

    private void reset() {
        callback.getDataMaps().clear();
        failures.clear();
    }

    // ===== documents =====

    @Test
    public void test_indexesPublishedArticles() {
        defaultFixture();

        crawl();

        assertEquals(1, callback.size());
        final Map<String, Object> doc = doc("a");
        assertEquals(server.url() + "/kb_view.do?sys_kb_id=" + id("a"), doc.get("url"));
        assertEquals("title a", doc.get("title"));
        assertEquals("text of a", doc.get("content").toString().strip());
        assertEquals("KB1", doc.get("number"));
        assertEquals("KB kb", doc.get("knowledge_base"));
        assertEquals("en", doc.get("language"));
        assertEquals(Date.from(java.time.Instant.parse("2026-01-01T01:02:03Z")), doc.get("created"));
        assertEquals(Date.from(java.time.Instant.parse("2026-02-03T04:05:06Z")), doc.get("updated"));
        assertEquals(Date.from(java.time.Instant.parse("2100-01-01T00:00:00Z")), doc.get("valid_to"));
        assertNull(doc.get("secret"));
        assertEquals(List.of("1alice", "1bob"), roles("a"));
    }

    @Test
    public void test_htmlBecomesTextAndKeepsNonAsciiCharacters() {
        defaultFixture();
        article("ja", "kb", "text", "<p>\u7d4c\u8cbb\u7cbe\u7b97</p><script>var hidden;</script><div>Caf\u00e9 &amp; co</div>");
        article("wiki", "kb", "article_type", "wiki", "wiki", "== heading ==\nwiki body", "text", "<p>unused</p>");

        crawl();

        final String content = doc("ja").get("content").toString();
        assertTrue(content, content.contains("\u7d4c\u8cbb\u7cbe\u7b97"));
        assertTrue(content, content.contains("Caf\u00e9 & co"));
        assertFalse(content, content.contains("<"));
        assertFalse(content, content.contains("hidden"));
        assertEquals("== heading ==\nwiki body", doc("wiki").get("content"));
    }

    @Test
    public void test_onlyCurrentPublishedArticlesOfActiveKnowledgeBases() {
        defaultFixture();
        final LocalDate today = LocalDate.now(ZoneOffset.UTC);
        article("today", "kb", "valid_to", today.toString());
        article("expired", "kb", "valid_to", today.minusDays(1).toString());
        article("endless", "kb", "valid_to", "");
        article("draft", "kb", "workflow_state", "draft");
        article("retired", "kb", "workflow_state", "retired");
        article("inactive", "kb", "active", "false");
        article("block", "kb", "sys_class_name", "kb_knowledge_block");
        article("template", "kb", "sys_class_name", "kb_template_how_to");
        knowledgeBase("old", "active", "false");
        article("in_old", "old");

        crawl();

        assertEquals(List.of("a", "template", "today"), indexed());
    }

    @Test
    public void test_drafts_areNotIndexed_evenWhenServiceNowIgnoresTheQuery() {
        defaultFixture();
        article("draft", "kb", "workflow_state", "draft");
        server.ignoreConditions();

        crawl(params(), null, "Rconfig");

        assertEquals(List.of("a"), indexed());
    }

    @Test
    public void test_requestsAreAuthenticatedWithClientCredentials() {
        defaultFixture();

        crawl();

        final ServiceNowMockServer.Request token = server.requests().get(0);
        assertEquals("POST", token.method());
        assertEquals("/oauth_token.do", token.path());
        assertEquals("grant_type=client_credentials&client_id=test-client&client_secret=" + SECRET, token.body());
        assertTrue(server.requests().stream().skip(1).allMatch(r -> "Bearer token-1".equals(r.authorization())));
        assertTrue(server.requests().stream().skip(1).allMatch(r -> "GET".equals(r.method())));
        assertTrue(server.requests()
                .stream()
                .skip(1)
                .allMatch(r -> "true".equals(r.params().get("sysparm_exclude_reference_link"))
                        && r.params().get("sysparm_query").endsWith("ORDERBYsys_id") && !r.params().containsKey("sysparm_no_count")));
    }

    @Test
    public void test_onlyNamedKnowledgeBasesAreRead() {
        defaultFixture();
        knowledgeBase("other");
        kbCriteria(CAN_READ, "other", "readers");
        article("b", "other");

        crawl("knowledge_bases", id("other").toUpperCase());

        assertEquals(List.of("b"), indexed());
    }

    @Test
    public void test_aNamedKnowledgeBaseWhichIsNotReturnedFails() {
        defaultFixture();

        final String message = fails("knowledge_bases", id("kb") + "," + id("gone"));

        assertTrue(message, message.contains(id("gone")));
        assertEquals(List.of("a"), indexed());
        assertEquals(1, failures.size());
    }

    @Test
    public void test_noKnowledgeBaseAtAllFails() {
        assertTrue(fails().contains("no knowledge base"));
    }

    // ===== paging =====

    @Test
    public void test_readsEveryPageByAdvancingWithTheLimit() {
        defaultFixture();
        for (int i = 0; i < 150; i++) {
            article("p" + i, "kb");
        }

        crawl();

        assertEquals(151, callback.size());
        assertEquals(List.of("0", "100"), server.requests("kb_knowledge").stream().map(r -> r.params().get("sysparm_offset")).toList());
        assertEquals("100", server.requests("kb_knowledge").get(0).params().get("sysparm_limit"));
        assertEquals("1000", server.requests("sys_user").get(0).params().get("sysparm_limit"));
    }

    @Test
    public void test_aShortPageIsNotTheEnd() {
        defaultFixture();
        for (int i = 0; i < 150; i++) {
            article("p" + i, "kb");
        }
        // the hidden row is not counted, so that the first page is short and nothing else is wrong
        final String first = Stream.concat(Stream.of("a"), java.util.stream.IntStream.range(0, 150).mapToObj(i -> "p" + i))
                .map(ServiceNowMockServer::id)
                .sorted()
                .findFirst()
                .get();
        server.hide(first);
        server.setCountHidden(false);

        crawl();

        assertEquals(150, callback.size());
        assertEquals(List.of("0", "100"), server.requests("kb_knowledge").stream().map(r -> r.params().get("sysparm_offset")).toList());
    }

    @Test
    public void test_aLinkToTheNextPageIsFollowedBeyondTheTotal() {
        defaultFixture();
        for (int i = 0; i < 100; i++) {
            article("p" + i, "kb");
        }
        server.hide(Stream.concat(Stream.of("a"), java.util.stream.IntStream.range(0, 100).mapToObj(i -> "p" + i))
                .map(ServiceNowMockServer::id)
                .sorted()
                .findFirst()
                .get());
        server.setCountHidden(false);

        crawl();

        assertEquals(100, callback.size());
        assertEquals(List.of("0", "100"), server.requests("kb_knowledge").stream().map(r -> r.params().get("sysparm_offset")).toList());
    }

    @Test
    public void test_longListsOfReferencesAreSplit() {
        knowledgeBase("kb");
        final List<String> groups = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            user("u" + i);
            group("g" + i, "");
            members("g" + i, "u" + i);
            groups.add("g" + i);
        }
        criteria("readers", "group", String.join(",", groups));
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl();

        assertEquals(150, roles("a").size());
        assertEquals(2, server.requests("sys_user_grmember").size());
    }

    @Test
    public void test_aRowHiddenByAnAccessControlFails() {
        defaultFixture();
        article("secret", "kb");
        server.hide(id("secret"));

        assertTrue(fails().contains("kb_knowledge"));
    }

    @Test
    public void test_aHiddenPermissionRowFailsBeforeAnArticleIsStored() {
        defaultFixture();
        criteria("denied", "user", "bob");
        kbCriteria(CANNOT_READ, "kb", "denied");
        server.hide(id(CANNOT_READ + "kb" + "denied"));

        assertTrue(fails().contains(CANNOT_READ));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aListingWithoutATotalFails() {
        defaultFixture();
        server.omitTotal();

        assertTrue(fails().contains("kb_knowledge_base"));
    }

    @Test
    public void test_aMissingFieldFails() {
        defaultFixture();
        for (final String field : List.of("roles", "can_read_user_criteria", "cannot_read_user_criteria", "sys_domain", "valid_to",
                "text")) {
            server.clear("kb_knowledge");
            final Map<String, String> row = row("sys_id", id("x"), "number", "KB1", "short_description", "title x", "text", "x", "wiki", "",
                    "article_type", "text", "kb_knowledge_base", id("kb"), "workflow_state", "published", "active", "true", "valid_to",
                    "2100-01-01", "roles", "", "can_read_user_criteria", "", "cannot_read_user_criteria", "", "sys_domain", "global",
                    "language", "en", "sys_created_on", "", "sys_updated_on", "", "sys_class_name", "kb_knowledge");
            row.remove(field);
            server.add("kb_knowledge", row);
            reset();

            final String message = fails();

            assertTrue(field + ": " + message, message.contains("field " + field));
            assertEquals(0, callback.size());
        }
    }

    @Test
    public void test_aCriterionWithoutAFieldFails() {
        defaultFixture();
        server.clear("user_criteria");
        server.add("user_criteria", row("sys_id", id("readers"), "active", "true", "user", id("alice"), "group", "", "role", "", "company",
                "", "location", "", "advanced", "false", "script", "", "match_all", "false"));

        assertTrue(fails().contains("department"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_anIgnoredQueryOnAPermissionTableFails() {
        defaultFixture();
        knowledgeBase("other");
        criteria("others", "user", "carol");
        kbCriteria(CAN_READ, "other", "others");
        server.ignoreConditions();

        assertTrue(fails("knowledge_bases", "").contains(CAN_READ));
        assertEquals(0, callback.size());
    }

    // ===== allow sets =====

    @Test
    public void test_canReadCriteriaAreCombined() {
        defaultFixture();
        user("dan");
        user("erin");
        group("g", "");
        members("g", "carol");
        role("r", false, "dan");
        criteria("more", "group", "g", "role", "r");
        kbCriteria(CAN_READ, "kb", "more");

        crawl();

        assertEquals(List.of("1alice", "1bob", "1carol", "1dan"), roles("a"));
    }

    @Test
    public void test_onlyDirectMembersOfActiveGroupsAndNonElevatedRolesAreAllowed() {
        knowledgeBase("kb");
        user("alice");
        user("bob");
        user("carol");
        user("dan");
        group("g", "");
        group("child", "g");
        group("off", "", "active", "false");
        members("g", "alice");
        members("child", "bob");
        members("off", "carol");
        role("elevated", true, "dan");
        criteria("readers", "group", "g,off", "role", "elevated");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl();

        assertEquals(List.of("1alice"), roles("a"));
    }

    @Test
    public void test_anInactiveCanReadCriterionGrantsNothing() {
        knowledgeBase("kb");
        user("alice");
        criteria("readers", "user", "alice", "active", "false");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");
        blockAccess("false");

        crawl("public_permissions", "{role}guest");

        assertEquals(0, callback.size());
    }

    @Test
    public void test_matchAllWithOneValueIsThatValue() {
        knowledgeBase("kb");
        user("alice");
        user("bob");
        group("g", "");
        members("g", "alice", "bob");
        criteria("readers", "group", "g", "match_all", "true");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl();

        assertEquals(List.of("1alice", "1bob"), roles("a"));
    }

    @Test
    public void test_matchAllWithSeveralValuesInACanReadCriterionIsSkipped() {
        for (final String field : List.of("user", "group", "role")) {
            for (final String name : List.of("kb_knowledge_base", "kb_knowledge", CAN_READ, "user_criteria", "sys_user")) {
                server.clear(name);
            }
            reset();
            defaultFixture();
            group("g1", "");
            group("g2", "");
            role("r1", false);
            role("r2", false);
            final String values = switch (field) {
            case "user" -> "alice,bob";
            case "group" -> "g1,g2";
            default -> "r1,r2";
            };
            criteria("all", field, values, "match_all", "true");

            // of an article
            article("b", "kb", "can_read_user_criteria", ids("all"));
            List<String> warnings = warnings(this::crawlDefault);
            assertEquals(field, List.of("a"), indexed());
            assertTrue(field + warnings, warnings.stream().anyMatch(w -> w.contains(id("b")) && w.contains("requires all of")));

            // of the knowledge base
            kbCriteria(CAN_READ, "kb", "all");
            reset();
            warnings = warnings(this::crawlDefault);
            assertEquals(field, 0, callback.size());
            assertTrue(field + warnings, warnings.stream().anyMatch(w -> w.contains(id("kb")) && w.contains("requires all of")));
            assertTrue(field, failures.isEmpty());
        }
    }

    @Test
    public void test_matchAllWithSeveralValuesStillDeniesEachOfThem() {
        defaultFixture();
        user("dan");
        criteria("more", "user", "dan");
        kbCriteria(CAN_READ, "kb", "more");
        criteria("denied", "user", "alice,bob", "match_all", "true");
        kbCriteria(CANNOT_READ, "kb", "denied");

        crawl();

        assertEquals(List.of("1dan"), roles("a"));
    }

    @Test
    public void test_lockedAndInactiveUsersAreNotReaders() {
        knowledgeBase("kb");
        user("alice");
        user("gone", "active", "false");
        user("locked", "locked_out", "true");
        criteria("readers", "user", "alice,gone,locked");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl();

        assertEquals(List.of("1alice"), roles("a"));
    }

    @Test
    public void test_userNameEmailKeepsItsCase() {
        defaultFixture();

        crawl("user_name", "email");

        assertEquals(List.of("1alice@Example.com", "1bob@Example.com"), roles("a"));
    }

    @Test
    public void test_namesWhichCannotBeUsedAreDropped() {
        knowledgeBase("kb");
        user("alice");
        user("guest");
        user("Guest", "sys_id", id("upper_guest"));
        user("slash", "user_name", "DOMAIN\\\\alice");
        user("blank", "user_name", "");
        criteria("readers", "user", "alice,guest,upper_guest,slash,blank");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl();

        assertEquals(List.of("1alice"), roles("a"));
    }

    @Test
    public void test_aSharedNameIsGrantedOnlyWhenEveryAccountReads() {
        knowledgeBase("kb");
        user("alice", "email", "shared@example.com");
        user("bob", "email", "Shared@Example.com");
        user("carol", "email", "carol@example.com");
        user("old", "email", "carol@example.com", "active", "false");
        user("dan", "email", "dan@example.com");
        user("dan2", "email", "dan@example.com");
        criteria("readers", "user", "alice,carol,dan,dan2");
        kbCriteria(CAN_READ, "kb", "readers");
        article("a", "kb");

        crawl("user_name", "email");

        assertEquals(List.of("1dan@example.com"), roles("a"));
    }

    // ===== deny sets =====

    @Test
    public void test_cannotReadAndCannotContributeRemoveReaders() {
        defaultFixture();
        criteria("no_bob", "user", "bob");
        kbCriteria(CANNOT_READ, "kb", "no_bob");

        crawl();

        assertEquals(List.of("1alice"), roles("a"));

        server.clear(CANNOT_READ);
        kbCriteria(CANNOT_CONTRIBUTE, "kb", "no_bob");
        reset();
        crawl();

        assertEquals(List.of("1alice"), roles("a"));
    }

    @Test
    public void test_denyIncludesChildGroupsInactiveGroupsAndInactiveCriteria() {
        knowledgeBase("kb");
        for (final String name : List.of("alice", "bob", "carol", "dan", "erin")) {
            user(name);
        }
        group("g", "grandchild");
        group("child", "g", "active", "false");
        group("grandchild", "child");
        members("g", "alice");
        members("child", "bob");
        members("grandchild", "carol");
        criteria("readers", "user", "alice,bob,carol,dan,erin");
        criteria("no_group", "group", "g", "active", "false");
        criteria("no_dan", "user", "dan", "active", "false");
        kbCriteria(CAN_READ, "kb", "readers");
        kbCriteria(CANNOT_READ, "kb", "no_group", "no_dan");
        article("a", "kb");

        crawl();

        assertEquals(List.of("1erin"), roles("a"));
    }

    @Test
    public void test_articleCriteriaRestrictTheKnowledgeBase() {
        defaultFixture();
        criteria("article_readers", "user", "bob,carol");
        criteria("no_bob", "user", "bob");
        article("b", "kb", "can_read_user_criteria", ids("article_readers"));
        article("c", "kb", "cannot_read_user_criteria", ids("no_bob"));
        article("d", "kb", "can_read_user_criteria", ids("article_readers"), "cannot_read_user_criteria", ids("no_bob"), "number", "KBd");

        crawl();

        assertEquals(List.of("1alice", "1bob"), roles("a"));
        assertEquals(List.of("1bob"), roles("b"));
        assertEquals(List.of("1alice"), roles("c"));
        assertEquals(List.of("a", "b", "c"), indexed());
    }

    // ===== open and closed knowledge bases =====

    @Test
    public void test_anOpenKnowledgeBaseGetsThePublicPermissions() {
        knowledgeBase("kb");
        user("alice");
        article("a", "kb");
        blockAccess("false");

        crawl("public_permissions", "{role}guest,{group}staff", "default_permissions", "{group}audit");

        assertEquals(List.of("2audit", "2staff", "Rguest"), roles("a"));
    }

    @Test
    public void test_anOpenArticleWithoutPublicOrDefaultPermissionsIsNotIndexed() {
        knowledgeBase("kb");
        user("alice");
        article("a", "kb");
        blockAccess("false");

        crawl();

        assertEquals(0, callback.size());

        crawl("default_permissions", "{group}audit");

        assertEquals(List.of("2audit"), roles("a"));
    }

    @Test
    public void test_aRestrictedArticleDoesNotGetThePublicPermissions() {
        knowledgeBase("kb");
        user("alice");
        user("bob");
        criteria("article_readers", "user", "bob");
        criteria("nobody", "user", "alice", "active", "false");
        article("a", "kb", "can_read_user_criteria", ids("article_readers"));
        article("b", "kb", "can_read_user_criteria", ids("nobody"));
        blockAccess("false");

        crawl("public_permissions", "{role}guest");

        assertEquals(List.of("a"), indexed());
        assertEquals(List.of("1bob"), roles("a"));
    }

    @Test
    public void test_anOpenKnowledgeBaseWithADenyIsSkipped() {
        knowledgeBase("kb");
        user("alice");
        criteria("no_alice", "user", "alice");
        kbCriteria(CANNOT_CONTRIBUTE, "kb", "no_alice");
        article("a", "kb");
        knowledgeBase("open");
        article("b", "open", "cannot_read_user_criteria", ids("no_alice"));
        blockAccess("false");

        final List<String> warnings = warnings(() -> crawl("public_permissions", "{role}guest", "default_permissions", "{group}audit"));

        assertEquals(0, callback.size());
        assertEquals(warnings.toString(), 2, warnings.stream().filter(w -> w.contains("open to everyone but")).count());
    }

    @Test
    public void test_aKnowledgeBaseWithoutCanReadIsClosedUnlessThePropertySaysFalse() {
        knowledgeBase("kb");
        user("alice");
        article("a", "kb");
        for (final String value : new String[] { "true", null, "", "no" }) {
            server.clear("sys_properties");
            if (value != null) {
                blockAccess(value);
            }
            reset();

            crawl("public_permissions", "{role}guest");

            assertEquals(String.valueOf(value), 0, callback.size());
        }
        blockAccess("false");
        server.hide(id("property"));
        crawl("public_permissions", "{role}guest");
        assertEquals("hidden property", 0, callback.size());

        server.on("/api/now/table/sys_properties", status(403, Map.of()));
        crawl("public_permissions", "{role}guest", "default_permissions", "{group}audit");
        assertEquals(List.of("2audit"), roles("a"));
    }

    @Test
    public void test_aServerErrorOfThePropertyFails() {
        defaultFixture();
        server.on("/api/now/table/sys_properties", status(500, Map.of()));

        assertTrue(fails().contains("500"));
    }

    @Test
    public void test_aClosedKnowledgeBaseGrantsNothingToArticleReaders() {
        knowledgeBase("kb");
        user("alice");
        criteria("article_readers", "user", "alice");
        article("a", "kb", "can_read_user_criteria", ids("article_readers"));

        crawl("default_permissions", "{group}audit");

        assertEquals(List.of("2audit"), roles("a"));
    }

    // ===== what cannot be evaluated =====

    private static final String[][] UNSUPPORTED = { { "company", "acme" }, { "location", "tokyo" }, { "department", "it" },
            { "advanced", "true" }, { "script", "answer = true;" }, { "user", "" } };

    @Test
    public void test_unsupportedCriteriaSkipTheKnowledgeBase() {
        for (final String table : List.of(CAN_READ, CANNOT_READ, CANNOT_CONTRIBUTE)) {
            for (final String[] unsupported : UNSUPPORTED) {
                assertKnowledgeBaseSkipped(table, unsupported);
            }
            assertKnowledgeBaseSkipped(table, "user", "carol", "group", "g", "match_all", "true");
        }
        for (final String table : List.of(CANNOT_READ, CANNOT_CONTRIBUTE)) {
            assertKnowledgeBaseSkipped(table, "role", "r");
            assertKnowledgeBaseSkipped(table, "role", "r", "active", "false");
        }
    }

    private void assertKnowledgeBaseSkipped(final String table, final String... fields) {
        for (final String name : List.of("kb_knowledge_base", "kb_knowledge", CAN_READ, CANNOT_READ, CANNOT_CONTRIBUTE, "user_criteria",
                "sys_user", "sys_user_group", "sys_user_role")) {
            server.clear(name);
        }
        reset();
        defaultFixture();
        group("g", "");
        role("r", false);
        criteria("bad", fields);
        kbCriteria(table, "kb", "bad");
        final String label = table + " " + List.of(fields);

        final List<String> warnings = warnings(() -> crawl("public_permissions", "{role}guest", "default_permissions", "{group}audit"));

        assertEquals(label, 0, callback.size());
        assertTrue(label + warnings, warnings.stream().anyMatch(w -> w.contains(id("kb"))));
        assertTrue(label, failures.isEmpty());
    }

    @Test
    public void test_unsupportedCriteriaOfAnArticleSkipTheArticleOnly() {
        defaultFixture();
        group("g", "");
        role("r", false);
        final List<String> skipped = new ArrayList<>();
        for (final String field : List.of("can_read_user_criteria", "cannot_read_user_criteria")) {
            for (final String[] unsupported : UNSUPPORTED) {
                final String name = field + unsupported[0];
                criteria(name, unsupported);
                article(name, "kb", field, ids(name));
                skipped.add(name);
            }
            criteria(field + "all", "user", "carol", "group", "g", "match_all", "true");
            article(field + "all", "kb", field, ids(field + "all"));
            skipped.add(field + "all");
        }
        criteria("deny_role", "role", "r");
        article("deny_role", "kb", "cannot_read_user_criteria", ids("deny_role"));
        skipped.add("deny_role");

        final List<String> warnings = warnings(this::crawlDefault);

        assertEquals(List.of("a"), indexed());
        skipped.forEach(name -> assertTrue(name, warnings.stream().anyMatch(w -> w.contains(id(name)))));
    }

    private void crawlDefault() {
        crawl();
    }

    @Test
    public void test_articlesWithRolesBlocksOrADomainAreSkipped() {
        defaultFixture();
        article("with_role", "kb", "roles", "itil");
        article("with_block", "kb");
        article("domain", "kb", "sys_domain", id("domain_a"));
        server.add(BLOCKS, row("sys_id", id("link"), "knowledge", id("with_block")));
        knowledgeBase("domain_kb", "sys_domain", id("domain_a"));
        kbCriteria(CAN_READ, "domain_kb", "readers");
        article("in_domain_kb", "domain_kb");

        final List<String> warnings = warnings(this::crawlDefault);

        assertEquals(List.of("a"), indexed());
        assertEquals(warnings.toString(), 4, warnings.size());
        assertTrue(failures.isEmpty());
    }

    @Test
    public void test_withoutTheBlockPluginThereAreNoBlocks() {
        defaultFixture();
        server.drop(BLOCKS);

        crawl();

        assertEquals(List.of("a"), indexed());
    }

    @Test
    public void test_anUnreadableBlockTableFails() {
        defaultFixture();
        for (final ServiceNowMockServer.Response response : List.of(status(403, Map.of()), status(400, Map.of()))) {
            server.on("/api/now/table/" + BLOCKS, response);

            fails();

            assertEquals(0, callback.size());
        }
    }

    @Test
    public void test_aBlockLinkWithoutItsArticleFails() {
        defaultFixture();
        server.add(BLOCKS, row("sys_id", id("link"), "knowledge", ""));

        assertTrue(fails().contains("knowledge"));
    }

    // ===== unreadable references =====

    @Test
    public void test_referencedRecordsWhichAreNotReturnedFail() {
        defaultFixture();
        kbCriteria(CANNOT_READ, "kb", "missing_criterion");

        assertTrue(fails().contains(id("missing_criterion")));
        assertEquals(0, callback.size());

        for (final String field : List.of("user", "group", "role")) {
            server.clear(CANNOT_READ);
            server.clear(CAN_READ);
            server.clear("user_criteria");
            criteria("broken", field, "nobody_" + field);
            kbCriteria(CAN_READ, "kb", "broken");
            reset();

            final String message = fails();

            assertTrue(field + message, message.contains(id("nobody_" + field)));
            assertEquals(0, callback.size());
        }
    }

    @Test
    public void test_aMembershipWithoutAUserFails() {
        defaultFixture();
        group("g", "");
        server.add("sys_user_grmember", row("sys_id", id("broken"), "group", id("g"), "user", ""));
        criteria("no_group", "group", "g");
        kbCriteria(CANNOT_READ, "kb", "no_group");

        assertTrue(fails().contains("sys_user_grmember"));
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aFailedKnowledgeBaseFailsTheCrawlAfterTheOthers() {
        defaultFixture();
        knowledgeBase("broken");
        article("b", "broken");
        kbCriteria(CAN_READ, "broken", "missing");

        final String message = fails();

        assertTrue(message, message.contains(id("broken")));
        assertEquals(List.of("a"), indexed());
        assertEquals(List.of(server.url() + "/kb_knowledge_base.do?sys_id=" + id("broken")), failures);
    }

    // ===== the script decides =====

    @Test
    public void test_withoutARoleReferenceOnlyThePermissionsFieldApplies() {
        defaultFixture();
        article("with_role", "kb", "roles", "itil");

        crawl(params("user_name", "", "default_permissions", "{group}audit"), null, "Rconfig");

        assertEquals(List.of("a", "with_role"), indexed());
        assertEquals(List.of(), roles("a"));
        for (final String table : List.of("sys_properties", "sys_user", CAN_READ, "user_criteria", BLOCKS)) {
            assertEquals(table, 0, server.requests(table).size());
        }
        assertFalse("", server.requests("kb_knowledge").get(0).params().get("sysparm_fields").contains("criteria"));
    }

    @Test
    public void test_thePermissionsFieldIsAddedToTheRoles() {
        defaultFixture();

        crawl(params(), "servicenow.roles", "Rconfig", "2staff");

        assertEquals(List.of("1alice", "1bob", "2staff"), roles("a"));
        assertTrue(((List<?>) doc("a").get(ROLE)).contains("Rconfig"));
    }

    @Test
    public void test_anArticleWithoutReadersIsNotIndexedForThePermissionsFieldAlone() {
        knowledgeBase("kb");
        article("a", "kb");

        crawl();

        assertEquals(0, callback.size());
    }

    @Test
    public void test_thereIsNoSwitchBesideTheScript() {
        defaultFixture();

        crawl("permission_sync", "false");

        assertEquals(List.of("1alice", "1bob"), roles("a"));
    }

    @Test
    public void test_userNameIsRequired() {
        defaultFixture();

        assertTrue(fails("user_name", "").contains("user_name"));
        assertTrue(fails("user_name", "login").contains("user_name"));
        assertEquals(0, server.requests().size());
    }

    @Test
    public void test_aGuestRoleIsWarnedAboutOncePerCrawl() {
        defaultFixture();
        article("b", "kb");

        assertEquals(1L, guestWarnings(warnings(() -> crawl("default_permissions", "{role}guest"))));
        assertEquals(1L, guestWarnings(warnings(() -> crawl(params(), "servicenow.roles", "Rguest"))));
        assertEquals(0L, guestWarnings(warnings(() -> crawl("public_permissions", "{role}guest"))));
        assertEquals(0L, guestWarnings(warnings(() -> crawl(params("default_permissions", "{role}guest"), null, "Rguest"))));
    }

    private static long guestWarnings(final List<String> warnings) {
        return warnings.stream().filter(message -> message.contains("guest role")).count();
    }

    @Test
    public void test_keepExpiresDocsIsOffWhileTheRolesAreUsed() {
        assertEquals("false", keepExpiresDocs("user_name=email", "role=servicenow.roles"));
        assertNull("no reference", keepExpiresDocs("user_name=email", "url=servicenow.url"));
        assertNull("no script", keepExpiresDocs("user_name=email", ""));
        assertEquals("true", keepExpiresDocs("keep_expires_docs=true", "role=servicenow.roles"));
    }

    private String keepExpiresDocs(final String handlerParameter, final String handlerScript) {
        final DataConfig dataConfig = new DataConfig();
        dataConfig.setHandlerParameter(handlerParameter);
        dataConfig.setHandlerScript(handlerScript);
        dataConfig.setBoost(1.0f);
        final ServiceNowDataStore store = new ServiceNowDataStore() {
            @Override
            protected void storeData(final DataConfig config, final IndexUpdateCallback callback, final DataStoreParams paramMap,
                    final Map<String, String> scriptMap, final Map<String, Object> defaultDataMap) {
                // only the parameters are of interest
            }
        };
        final DataStoreParams initParamMap = new DataStoreParams();
        store.store(dataConfig, callback, initParamMap);
        return initParamMap.getAsString("keep_expires_docs");
    }

    // ===== failures =====

    @Test
    public void test_aScriptFailureFailsTheCrawl() {
        defaultFixture();

        final DataStoreException e = assertThrows(DataStoreException.class,
                () -> dataStore.storeData(new DataConfig(), callback, params(), Map.of("url", "boom"), new HashMap<>()));

        assertTrue(e.getMessage(), e.getMessage().contains("could not be indexed"));
    }

    @Test
    public void test_anIndexingFailureFailsTheCrawl() {
        defaultFixture();
        callback.failWith(new IllegalStateException("bulk rejected"));

        assertTrue(fails().contains("could not be indexed"));
        assertEquals(1, failures.size());
    }

    @Test
    public void test_rateLimitsAndServerErrorsAreRetried() {
        defaultFixture();
        server.on("/api/now/table/kb_knowledge", status(429, Map.of("Retry-After", "7")), status(500, Map.of()),
                status(429, Map.of("Retry-After", "100000")), pass());

        crawl();

        assertEquals(1, callback.size());
        assertEquals(List.of(7000L, 2000L, 600000L), sleeps);
    }

    @Test
    public void test_retriesAreBounded() {
        defaultFixture();
        server.on("/api/now/table/kb_knowledge", status(502, Map.of()));

        fails("max_retry_count", "2");

        assertEquals(3, server.requests("kb_knowledge").size());
    }

    @Test
    public void test_anExpiredTokenIsRenewedOnce() {
        defaultFixture();
        server.on("/api/now/table/kb_knowledge", status(401, Map.of()), pass());

        crawl();

        assertEquals(1, callback.size());
        assertEquals(2L, server.requests().stream().filter(r -> r.path().equals("/oauth_token.do")).count());
    }

    @Test
    public void test_aTokenWhichIsStillRefusedFails() {
        defaultFixture();
        server.on("/api/now/table/kb_knowledge_base", status(401, Map.of()));

        assertTrue(fails().contains("401"));
        assertEquals(2, server.requests("kb_knowledge_base").size());
    }

    @Test
    public void test_aRefusedClientFailsWithoutTheSecretInTheMessage() {
        defaultFixture();
        server.on("/oauth_token.do", status(401, Map.of()));

        final String message = fails();

        assertTrue(message, message.contains("401"));
        assertFalse(message, message.contains(SECRET));
    }

    @Test
    public void test_redirectsAreNotFollowed() {
        defaultFixture();
        server.on("/oauth_token.do", status(302, Map.of("Location", server.url() + "/elsewhere")));

        assertTrue(fails().contains("302"));
        assertEquals(1, server.requests().size());
    }

    @Test
    public void test_aPageWhichIsNotJsonFails() {
        defaultFixture();
        server.on("/api/now/table/kb_knowledge_base", ok("<html><body>Instance hibernating</body></html>"));

        fails("max_retry_count", "0");
        assertEquals(0, callback.size());
    }

    @Test
    public void test_aStoppedCrawlFails() throws Exception {
        defaultFixture();
        final Field alive = org.codelibs.fess.ds.AbstractDataStore.class.getDeclaredField("alive");
        alive.setAccessible(true);
        alive.set(dataStore, false);

        fails();

        assertEquals(0, callback.size());
    }

    @Test
    public void test_settingsAreChecked() {
        assertTrue(fails("url", "ftp://example.com").contains("url"));
        assertTrue(fails("url", "").contains("url"));
        assertTrue(fails("client_id", "").contains("client_id"));
        assertTrue(fails("client_secret", "").contains("client_secret"));
        assertTrue(fails("knowledge_bases", "abc^active=false").contains("knowledge_bases"));
        assertTrue(fails("max_retry_count", "x").contains("max_retry_count"));
        assertTrue(fails("default_permissions", "{role}").contains("default_permissions"));
        assertEquals(0, server.requests().size());
    }
}
