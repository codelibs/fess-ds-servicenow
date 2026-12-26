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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codelibs.core.lang.StringUtil;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.util.ComponentUtil;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Who may read the articles of a knowledge base, derived from its user criteria and those of the
 * articles. Every doubt narrows: an allow list takes the narrowest reading of a criterion, a deny list
 * the widest, and what cannot be evaluated here is reported so that the document is left out.
 */
public class ServiceNowReaders {

    private static final Logger logger = LogManager.getLogger(ServiceNowReaders.class);

    /** What a ServiceNow user is called in Fess. */
    public enum UserName {
        /** The user ID. */
        USER_NAME,
        /** The mail address. */
        EMAIL
    }

    /** The system property which closes a knowledge base without a "Can Read" criterion. */
    protected static final String BLOCK_ACCESS_PROPERTY = "glide.knowman.block_access_with_no_user_criteria";

    private static final int PAGE_SIZE = 1000;

    /** The number of values of one {@code IN} condition, which keeps the URL short. */
    private static final int IN_SIZE = 100;

    private static final List<String> CRITERIA_FIELDS = List.of("user", "group", "role", "company", "location", "department");

    /** The criteria fields which an allow list evaluates. */
    private static final Set<String> ALLOW_FIELDS = Set.of("user", "group", "role");

    /** The criteria fields which a deny list evaluates. */
    private static final Set<String> DENY_FIELDS = Set.of("user", "group");

    /**
     * The criteria of a knowledge base or an article.
     *
     * @param allow the IDs of the users who may read, or {@code null} when there is no restriction
     * @param deny the IDs of the users who must not read
     * @param denied whether there is a criterion which denies
     * @param unsupported why the criteria cannot be evaluated, or {@code null}
     */
    public record Rules(Set<String> allow, Set<String> deny, boolean denied, String unsupported) {
    }

    private record User(String name, boolean reader) {
    }

    private final ServiceNowClient client;

    /** Every account, keyed by its ID. */
    private final Map<String, User> users = new HashMap<>();

    /** How many accounts have a name, ignoring case. */
    private final Map<String, Integer> names = new HashMap<>();

    private final boolean closedWithoutCanRead;

    private final Map<String, JsonNode> criteria = new HashMap<>();

    /** The groups, keyed by their IDs; read when the first criterion names a group. */
    private Map<String, JsonNode> groups;

    private final Map<String, Set<String>> groupMembers = new HashMap<>();

    private final Map<String, Set<String>> roleMembers = new HashMap<>();

    /**
     * Reads the accounts and how a knowledge base without a "Can Read" criterion is treated.
     *
     * @param client the client
     * @param userName what a user is called in Fess
     */
    public ServiceNowReaders(final ServiceNowClient client, final UserName userName) {
        this.client = client;
        closedWithoutCanRead = readClosedWithoutCanRead();
        final String field = userName.name().toLowerCase(Locale.ROOT);
        for (final JsonNode user : client.list("sys_user", "", List.of(field, "active", "locked_out"), PAGE_SIZE)) {
            final String name = user.path(field).asText().trim();
            final boolean reader = "true".equals(user.path("active").asText()) && "false".equals(user.path("locked_out").asText());
            users.put(user.path("sys_id").asText(), new User(name, reader));
            names.merge(name.toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
    }

    private boolean readClosedWithoutCanRead() {
        try {
            final List<JsonNode> properties =
                    client.list("sys_properties", "name=" + BLOCK_ACCESS_PROPERTY, List.of("name", "value"), PAGE_SIZE)
                            .stream()
                            .filter(property -> BLOCK_ACCESS_PROPERTY.equals(property.path("name").asText()))
                            .toList();
            return properties.isEmpty()
                    || !properties.stream().allMatch(property -> "false".equalsIgnoreCase(property.path("value").asText().trim()));
        } catch (final ServiceNowApiException e) {
            // refused, or a row is hidden
            if (e.getStatus() != 403 && e.getStatus() != 200) {
                throw e;
            }
            logger.warn("{} cannot be read, so a knowledge base without a Can Read criterion is treated as closed.", BLOCK_ACCESS_PROPERTY,
                    e);
            return true;
        }
    }

    /**
     * Reads the criteria of a knowledge base.
     *
     * @param knowledgeBaseId the knowledge base
     * @return its rules
     */
    public Rules ofKnowledgeBase(final String knowledgeBaseId) {
        final List<String> canRead = readCriteriaIds("kb_uc_can_read_mtom", knowledgeBaseId);
        final List<String> cannot = new ArrayList<>(readCriteriaIds("kb_uc_cannot_read_mtom", knowledgeBaseId));
        cannot.addAll(readCriteriaIds("kb_uc_cannot_contribute_mtom", knowledgeBaseId));
        final Rules rules = evaluate(canRead, cannot);
        if (canRead.isEmpty() && closedWithoutCanRead && rules.unsupported() == null) {
            return new Rules(Set.of(), rules.deny(), rules.denied(), null);
        }
        return rules;
    }

    /**
     * Evaluates criteria.
     *
     * @param canRead the IDs of the "Can Read" criteria; empty means no restriction
     * @param cannotRead the IDs of the criteria which deny
     * @return the rules
     */
    public Rules evaluate(final List<String> canRead, final List<String> cannotRead) {
        final List<String> ids = new ArrayList<>(canRead);
        ids.addAll(cannotRead);
        readCriteria(ids);

        Set<String> allow = null;
        if (!canRead.isEmpty()) {
            allow = new HashSet<>();
            for (final String id : canRead) {
                final JsonNode criterion = criteria.get(id);
                // an inactive criterion grants nothing
                if (!"true".equals(criterion.path("active").asText())) {
                    continue;
                }
                String unsupported = checkSupported(criterion, ALLOW_FIELDS);
                if (unsupported == null) {
                    unsupported = checkOneValue(criterion);
                }
                if (unsupported != null) {
                    return new Rules(Set.of(), Set.of(), false, unsupported);
                }
                allow.addAll(split(criterion.path("user").asText()));
                final List<String> groupIds = split(criterion.path("group").asText());
                if (!groupIds.isEmpty()) {
                    final Map<String, JsonNode> all = getGroups(groupIds);
                    // direct members of active groups only
                    allow.addAll(getMembers(groupMembers, "sys_user_grmember", "group",
                            groupIds.stream().filter(group -> "true".equals(all.get(group).path("active").asText())).toList()));
                }
                final List<String> roleIds = split(criterion.path("role").asText());
                if (!roleIds.isEmpty()) {
                    allow.addAll(getMembers(roleMembers, "sys_user_has_role", "role", getGrantingRoles(roleIds)));
                }
            }
        }

        final Set<String> deny = new HashSet<>();
        for (final String id : cannotRead) {
            // a deny counts whether or not the criterion is active
            final JsonNode criterion = criteria.get(id);
            final String unsupported = checkSupported(criterion, DENY_FIELDS);
            if (unsupported != null) {
                return new Rules(Set.of(), Set.of(), true, unsupported);
            }
            deny.addAll(split(criterion.path("user").asText()));
            final List<String> groupIds = split(criterion.path("group").asText());
            if (!groupIds.isEmpty()) {
                deny.addAll(getMembers(groupMembers, "sys_user_grmember", "group", withChildGroups(groupIds)));
            }
        }
        checkUsers(allow == null ? List.of() : allow);
        checkUsers(deny);
        return new Rules(allow, deny, !cannotRead.isEmpty(), null);
    }

    /**
     * Returns the user roles of accounts. A name which several accounts have is returned only when all of
     * them are readers.
     *
     * @param userIds the accounts which may read
     * @return their Fess roles
     */
    public List<String> toRoles(final Collection<String> userIds) {
        final Map<String, List<User>> readers = new HashMap<>();
        for (final String id : userIds) {
            final User user = users.get(id);
            if (user != null && user.reader()) {
                readers.computeIfAbsent(user.name().toLowerCase(Locale.ROOT), key -> new ArrayList<>()).add(user);
            }
        }
        final SystemHelper systemHelper = ComponentUtil.getSystemHelper();
        final List<String> guestRoles = ComponentUtil.getFessConfig().getSearchGuestRoleList();
        final Set<String> roles = new LinkedHashSet<>();
        readers.forEach((key, accounts) -> {
            // Fess drops everything up to a backslash from such a name, which would name someone else
            if (key.isEmpty() || key.contains("\\") || "guest".equals(key) || accounts.size() != names.get(key)) {
                return;
            }
            for (final User account : accounts) {
                final String role = systemHelper.getSearchRoleByUser(account.name());
                if (StringUtil.isNotBlank(role) && !guestRoles.contains(role)) {
                    roles.add(role);
                }
            }
        });
        return roles.stream().sorted().toList();
    }

    private static String checkSupported(final JsonNode criterion, final Set<String> supported) {
        final List<String> populated = CRITERIA_FIELDS.stream().filter(field -> !criterion.path(field).asText().isBlank()).toList();
        final String id = criterion.path("sys_id").asText();
        if (!"false".equals(criterion.path("advanced").asText()) || !criterion.path("script").asText().isBlank()) {
            return "the user criterion " + id + " is scripted";
        }
        if (populated.isEmpty()) {
            return "the user criterion " + id + " has no condition";
        }
        if (!supported.containsAll(populated)) {
            return "the user criterion " + id + " has a condition on " + String.join(", ", populated);
        }
        if (populated.size() > 1 && !"false".equals(criterion.path("match_all").asText())) {
            return "the user criterion " + id + " requires all of " + String.join(", ", populated);
        }
        return null;
    }

    /**
     * Whether "Match All" also combines the values of one field is not certain. An allow list takes the
     * narrowest reading, so it evaluates only a single value then; a deny list denies each of them.
     */
    private static String checkOneValue(final JsonNode criterion) {
        if ("false".equals(criterion.path("match_all").asText())) {
            return null;
        }
        return ALLOW_FIELDS.stream()
                .filter(field -> split(criterion.path(field).asText()).size() > 1)
                .findFirst()
                .map(field -> "the user criterion " + criterion.path("sys_id").asText() + " requires all of several values of " + field)
                .orElse(null);
    }

    private List<String> readCriteriaIds(final String table, final String knowledgeBaseId) {
        final List<String> ids = new ArrayList<>();
        for (final JsonNode record : listIn(table, "kb_knowledge_base", List.of(knowledgeBaseId), List.of("user_criteria"))) {
            ids.add(requireReference(record, "user_criteria", table));
        }
        return ids;
    }

    private void readCriteria(final List<String> ids) {
        final List<String> unread = ids.stream().filter(id -> !criteria.containsKey(id)).distinct().toList();
        if (unread.isEmpty()) {
            return;
        }
        final List<String> fields = new ArrayList<>(CRITERIA_FIELDS);
        fields.addAll(List.of("active", "advanced", "script", "match_all"));
        listIn("user_criteria", "sys_id", unread, fields).forEach(record -> criteria.put(record.path("sys_id").asText(), record));
        requireAll("user_criteria", unread, criteria.keySet());
    }

    private Map<String, JsonNode> getGroups(final List<String> ids) {
        if (groups == null) {
            final Map<String, JsonNode> all = new HashMap<>();
            client.list("sys_user_group", "", List.of("parent", "active"), PAGE_SIZE)
                    .forEach(group -> all.put(group.path("sys_id").asText(), group));
            groups = all;
        }
        requireAll("sys_user_group", ids, groups.keySet());
        return groups;
    }

    private List<String> withChildGroups(final List<String> ids) {
        final Map<String, List<String>> children = new HashMap<>();
        getGroups(ids).forEach((id, group) -> children.computeIfAbsent(group.path("parent").asText(), key -> new ArrayList<>()).add(id));
        final Set<String> result = new LinkedHashSet<>(ids);
        final List<String> queue = new ArrayList<>(result);
        for (int i = 0; i < queue.size(); i++) {
            for (final String child : children.getOrDefault(queue.get(i), List.of())) {
                if (result.add(child)) {
                    queue.add(child);
                }
            }
        }
        return queue;
    }

    /** Elevated roles are not held until the user elevates, so they grant nothing. */
    private List<String> getGrantingRoles(final List<String> ids) {
        final List<JsonNode> records = listIn("sys_user_role", "sys_id", ids, List.of("elevated_privilege"));
        requireAll("sys_user_role", ids, records.stream().map(record -> record.path("sys_id").asText()).toList());
        return records.stream()
                .filter(record -> "false".equals(record.path("elevated_privilege").asText()))
                .map(record -> record.path("sys_id").asText())
                .toList();
    }

    /** Returns the users of groups or roles, reading those which are not cached yet. */
    private Set<String> getMembers(final Map<String, Set<String>> cache, final String table, final String field, final List<String> ids) {
        final List<String> unread = ids.stream().filter(id -> !cache.containsKey(id)).distinct().toList();
        if (!unread.isEmpty()) {
            final Map<String, Set<String>> read = new HashMap<>();
            unread.forEach(id -> read.put(id, new HashSet<>()));
            for (final JsonNode record : listIn(table, field, unread, List.of("user"))) {
                read.get(record.path(field).asText()).add(requireReference(record, "user", table));
            }
            cache.putAll(read);
        }
        final Set<String> members = new HashSet<>();
        ids.forEach(id -> members.addAll(cache.get(id)));
        return members;
    }

    /**
     * Reads the records whose field is one of the values. ServiceNow ignores a condition on a field it
     * does not know, so a record which does not match fails the crawl.
     */
    private List<JsonNode> listIn(final String table, final String field, final List<String> values, final List<String> fields) {
        final List<String> requested = new ArrayList<>(fields);
        if (!"sys_id".equals(field)) {
            requested.add(field);
        }
        final List<JsonNode> records = new ArrayList<>();
        for (int i = 0; i < values.size(); i += IN_SIZE) {
            final List<String> chunk = values.subList(i, Math.min(i + IN_SIZE, values.size()));
            final Set<String> wanted = new HashSet<>(chunk);
            for (final JsonNode record : client.list(table, field + "IN" + String.join(",", chunk), requested, PAGE_SIZE)) {
                if (!wanted.contains(record.path(field).asText())) {
                    throw new DataStoreException(
                            "ServiceNow returned records of " + table + " which do not match the query on " + field + ".");
                }
                records.add(record);
            }
        }
        return records;
    }

    private void checkUsers(final Collection<String> ids) {
        requireAll("sys_user", ids, users.keySet());
    }

    private static void requireAll(final String table, final Collection<String> ids, final Collection<String> found) {
        final Set<String> known = found instanceof final Set<String> set ? set : new HashSet<>(found);
        for (final String id : ids) {
            if (!known.contains(id)) {
                throw new DataStoreException("ServiceNow did not return the record " + id + " of " + table + " which is referred to.");
            }
        }
    }

    private static String requireReference(final JsonNode record, final String field, final String table) {
        final String value = record.path(field).asText();
        if (!isId(value)) {
            throw new DataStoreException("ServiceNow did not return the " + field + " of a record of " + table + ".");
        }
        return value;
    }

    /**
     * Splits a list of references.
     *
     * @param value comma-separated IDs
     * @return the IDs
     */
    public static List<String> split(final String value) {
        if (StringUtil.isBlank(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(StringUtil::isNotBlank).peek(id -> {
            if (!isId(id)) {
                throw new DataStoreException("ServiceNow returned a reference which is not an ID.");
            }
        }).distinct().toList();
    }

    /** IDs are put into queries, where other characters would add conditions. */
    private static boolean isId(final String value) {
        return value.matches("[0-9A-Za-z_]+");
    }
}
