package app.geminipatch.extension;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class GeminiTaskHistory {
    private static final String DIAG_TAG = "GeminiHistoryDiag";
    private static final int PAGE_SIZE = 50;
    private static final int PAGE_LIMIT = 4;
    private static final int MAX_FALLBACK_ARGS = 3;

    private GeminiTaskHistory() {}

    /** Runs at the ordinary first history-page call site, where the existing service is account-scoped. */
    public static Object load(Object fetcher, Object[] arguments, String profile) throws Throwable {
        Bindings bindings = new Bindings(fetcher, profile);
        Method history = fetcher.getClass().getDeclaredMethod(bindings.name("historyMethod"), bindings.historyParameters());
        history.setAccessible(true);
        Flow flow;
        try {
            flow = new Flow(bindings, fetcher, history, arguments);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return call(history, fetcher, arguments);
        }
        // Passively record older paginated pages (page 2+) into GeminiChatLink without modifying results.
        if (arguments[0] != null || !flow.supportsFilter()) {
            return observeOnly(history, fetcher, arguments, flow);
        }

        Object[] wrapped = arguments.clone();
        wrapped[wrapped.length - 1] = flow.continuation(new Receive() {
            @Override public void accept(Object value) throws Throwable { flow.historyFinished(value); }
        });
        Object result = call(history, fetcher, wrapped);
        return result == flow.suspended ? result : flow.afterHistory(result);
    }

    private static Object observeOnly(Method history, Object fetcher, Object[] arguments, final Flow flow) throws Throwable {
        final Object original = arguments[arguments.length - 1];
        final Method resume = flow.resume;
        Object[] wrapped = arguments.clone();
        wrapped[wrapped.length - 1] = flow.continuation(new Receive() {
            @Override public void accept(Object value) throws Throwable {
                flow.recordPageRows(value, "paged");
                call(resume, original, value);
            }
        });
        Object result = call(history, fetcher, wrapped);
        if (result != flow.suspended) {
            flow.recordPageRows(result, "paged");
        }
        return result;
    }

    private interface Receive {
        void accept(Object outcome) throws Throwable;
    }

    private static final class Flow {
        final Bindings binding;
        final Object fetcher;
        final Method history;
        final Object[] baseArguments;
        final Object original;
        final Object service;
        final Object suspended;
        final Method listGoals;
        final Method resume;
        final Class<?> continuationType;
        final String filter;
        final AtomicBoolean finished = new AtomicBoolean();
        final Set<String> seenTokens = new HashSet<>();
        final List<Object> goals = new ArrayList<>();
        final List<Object> extraRows = new ArrayList<>();
        final List<Object[]> fallbackCandidates = new ArrayList<>();
        int primaryRegularCount = 0;
        Object historyPage;
        Object fallbackChatToken;

        Flow(Bindings binding, Object fetcher, Method history, Object[] arguments) throws ReflectiveOperationException {
            this.binding = binding;
            this.fetcher = fetcher;
            this.history = history;
            this.baseArguments = arguments.clone();
            original = arguments[arguments.length - 1];
            filter = arguments[1] instanceof Enum<?> ? ((Enum<?>) arguments[1]).name() : "ALL";
            continuationType = binding.type("continuationClass");
            resume = continuationType.getMethod("resumeWith", Object.class);
            suspended = binding.type("suspendedClass").getField(binding.name("suspendedField")).get(null);
            service = field(fetcher, binding.name("serviceField"));
            listGoals = binding.type("serviceClass").getDeclaredMethod(binding.name("goalsMethod"), int.class, String.class,
                    int.class, String.class, String.class, continuationType);
            listGoals.setAccessible(true);
            buildFallbackCandidates();
        }

        private void buildFallbackCandidates() {
            // In Google 17.82.x, arguments[2] (and sometimes [3]) carries the Pinned / NonPinned filter mode.
            for (int argIndex = 2; argIndex < baseArguments.length - 1; argIndex++) {
                Object current = baseArguments[argIndex];
                if (current instanceof Enum<?>) {
                    Enum<?> curEnum = (Enum<?>) current;
                    Object[] constants = curEnum.getDeclaringClass().getEnumConstants();
                    if (constants == null || constants.length <= 1) continue;
                    List<Object> preferred = new ArrayList<>();
                    List<Object> others = new ArrayList<>();
                    for (Object c : constants) {
                        if (c == curEnum || !(c instanceof Enum<?>)) continue;
                        String n = ((Enum<?>) c).name().toUpperCase(Locale.ROOT);
                        if (n.contains("NON_PIN") || n.contains("NONPIN") || n.contains("UNPIN")
                                || n.contains("NOT_PIN") || n.equals("ALL") || n.contains("REGULAR")) {
                            preferred.add(c);
                        } else if (!n.contains("ARCHIV") && !n.contains("DELET") && !n.contains("TRASH")
                                && !n.contains("INVALID") && !n.contains("UNKNOWN")) {
                            others.add(c);
                        }
                    }
                    preferred.addAll(others);
                    for (Object alt : preferred) {
                        if (fallbackCandidates.size() >= MAX_FALLBACK_ARGS) return;
                        Object[] copy = baseArguments.clone();
                        copy[argIndex] = alt;
                        fallbackCandidates.add(copy);
                    }
                } else if (current instanceof Boolean && argIndex == 2) {
                    if (fallbackCandidates.size() < MAX_FALLBACK_ARGS) {
                        Object[] copy = baseArguments.clone();
                        copy[argIndex] = Boolean.valueOf(!((Boolean) current).booleanValue());
                        fallbackCandidates.add(copy);
                    }
                }
            }
        }

        boolean supportsFilter() {
            return !"PINNED".equalsIgnoreCase(filter) && !"NONE".equalsIgnoreCase(filter);
        }

        boolean shouldTryRegularFallback(int regularCount) {
            if ("READY".equals(filter) || "NEEDS_ATTENTION".equals(filter)
                    || "IN_PROGRESS".equals(filter) || "PINNED".equalsIgnoreCase(filter)) {
                return false;
            }
            return regularCount <= 2;
        }

        Object continuation(Receive receive) {
            InvocationHandler handler = new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    switch (method.getName()) {
                        case "resumeWith": receive.accept(args[0]); return null;
                        case "getContext": return call(method, original);
                        case "equals": return proxy == args[0];
                        case "hashCode": return System.identityHashCode(proxy);
                        case "toString": return "Gemini history continuation";
                        default: throw new IllegalStateException(method.getName());
                    }
                }
            };
            return Proxy.newProxyInstance(continuationType.getClassLoader(),
                    new Class<?>[] { continuationType }, handler);
        }

        void historyFinished(Object outcome) throws Throwable {
            deliver(afterHistory(outcome));
        }

        Object afterHistory(Object outcome) throws Throwable {
            if (!binding.type("historyPageClass").isInstance(outcome)) return outcome;
            historyPage = outcome;
            int[] counts = countPage(outcome);
            primaryRegularCount = counts[3];
            logPageStats("primary", counts, baseArguments);
            recordPageRows(outcome, "primary");

            // If the primary history request returned 0-2 regular chats (e.g. broken Pinned/NonPinned split),
            // automatically probe alternate request modes on the same live fetcher before returning.
            if (shouldTryRegularFallback(primaryRegularCount) && !fallbackCandidates.isEmpty()) {
                return tryFallback(0);
            }
            return request(null, 0);
        }

        private Object tryFallback(final int index) throws Throwable {
            if (index >= fallbackCandidates.size()) {
                return request(null, 0);
            }
            final Object[] altArgs = fallbackCandidates.get(index).clone();
            altArgs[altArgs.length - 1] = continuation(new Receive() {
                @Override public void accept(Object value) throws Throwable {
                    deliver(handleFallbackResult(value, index, altArgs));
                }
            });
            Object outcome;
            try {
                outcome = call(history, fetcher, altArgs);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Throwable unavailable) {
                android.util.Log.i(DIAG_TAG, "fallback[" + index + "] error=" + unavailable.getClass().getSimpleName());
                return tryFallback(index + 1);
            }
            return outcome == suspended ? suspended : handleFallbackResult(outcome, index, altArgs);
        }

        private Object handleFallbackResult(Object outcome, int index, Object[] altArgs) throws Throwable {
            try {
                if (binding.type("failureClass").isInstance(outcome)) {
                    Object error = field(outcome, binding.name("failureField"));
                    if (error instanceof CancellationException) return outcome;
                    android.util.Log.i(DIAG_TAG, "fallback[" + index + "] failure="
                            + (error != null ? error.getClass().getSimpleName() : "null"));
                    return tryFallback(index + 1);
                }
                if (binding.type("historyPageClass").isInstance(outcome)) {
                    int[] counts = countPage(outcome);
                    logPageStats("fallback[" + index + "]", counts, altArgs);
                    recordPageRows(outcome, "fallback[" + index + "]");
                    List<?> rows = asList(field(outcome, binding.name("rowsField")));
                    Object token = field(outcome, binding.name("chatTokenField"));
                    if (rows != null && !rows.isEmpty()) {
                        extraRows.addAll(rows);
                        if (token != null && (fallbackChatToken == null || counts[3] > primaryRegularCount)) {
                            fallbackChatToken = token;
                        }
                    }
                    // Stop once a fallback yields substantially more regular conversations than the primary page.
                    if (counts[3] > primaryRegularCount && counts[3] > 2) {
                        return request(null, 0);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError changed) {
                android.util.Log.i(DIAG_TAG, "fallback[" + index + "] parseError=" + changed.getClass().getSimpleName());
            }
            return tryFallback(index + 1);
        }

        private int[] countPage(Object page) {
            int total = 0;
            int pinned = 0;
            int agent = 0;
            int regular = 0;
            try {
                List<?> rows = asList(field(page, binding.name("rowsField")));
                if (rows != null) {
                    total = rows.size();
                    for (Object row : rows) {
                        boolean isPinned = false;
                        boolean isAgent = false;
                        try { isPinned = Boolean.TRUE.equals(field(row, binding.name("threadPinnedField"))); } catch (Throwable ignored) {}
                        try { isAgent = Boolean.TRUE.equals(field(row, binding.name("threadAgentField"))); } catch (Throwable ignored) {}
                        if (isPinned) pinned++;
                        if (isAgent) agent++;
                        if (!isPinned && !isAgent) regular++;
                    }
                }
            } catch (Throwable ignored) {}
            return new int[] { total, pinned, agent, regular };
        }

        private void logPageStats(String label, int[] counts, Object[] args) {
            try {
                Object arg2 = args.length > 2 ? args[2] : null;
                Object arg3 = args.length > 3 ? args[3] : null;
                String a2 = arg2 instanceof Enum<?> ? ("enum:" + ((Enum<?>) arg2).name())
                        : (arg2 != null ? arg2.getClass().getSimpleName() : "null");
                String a3 = arg3 instanceof Enum<?> ? ("enum:" + ((Enum<?>) arg3).name())
                        : (arg3 != null ? arg3.getClass().getSimpleName() : "null");
                android.util.Log.i(DIAG_TAG, label + " filter=" + filter
                        + " total=" + counts[0] + " pinned=" + counts[1]
                        + " agent=" + counts[2] + " regular=" + counts[3]
                        + " arg2=" + a2 + " arg3=" + a3);
            } catch (Throwable ignored) {}
        }

        void recordPageRows(Object page, String label) {
            try {
                if (page == null || !binding.type("historyPageClass").isInstance(page)) return;
                List<?> rows = asList(field(page, binding.name("rowsField")));
                if (rows == null || rows.isEmpty()) return;
                int saved = 0;
                for (Object row : rows) {
                    try {
                        Object rawId = field(row, binding.name("threadIdField"));
                        Object rawTitle = field(row, binding.name("threadTitleField"));
                        boolean isPinned = false;
                        try { isPinned = Boolean.TRUE.equals(field(row, binding.name("threadPinnedField"))); } catch (Throwable ignored) {}
                        if (rawId instanceof String) {
                            recordChatLinkHistory((String) rawId, rawTitle instanceof String ? (String) rawTitle : null, isPinned);
                            saved++;
                        }
                    } catch (Throwable ignored) {}
                }
                if ("paged".equals(label)) {
                    android.util.Log.i(DIAG_TAG, "paged recorded=" + saved);
                }
            } catch (Throwable ignored) {}
        }

        Object request(String token, int pageIndex) throws Throwable {
            Object outcome;
            try {
                outcome = call(listGoals, service, PAGE_SIZE, token, 0, null, null,
                        continuation(new Receive() {
                            @Override public void accept(Object value) throws Throwable { deliver(receiveGoals(value, pageIndex)); }
                        }));
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception | LinkageError unavailable) {
                return merge();
            }
            return outcome == suspended ? suspended : receiveGoals(outcome, pageIndex);
        }

        Object receiveGoals(Object outcome, int pageIndex) throws Throwable {
            Object next = null;
            try {
                if (binding.type("failureClass").isInstance(outcome)) {
                    Object error = field(outcome, binding.name("failureField"));
                    if (error instanceof CancellationException) return outcome;
                } else if (binding.type("goalsPageClass").isInstance(outcome)) {
                    goals.addAll(asList(field(outcome, binding.name("goalsField"))));
                    next = field(outcome, binding.name("goalsTokenField"));
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError changed) {
                return merge();
            }
            if (next instanceof String && !((String) next).isEmpty() &&
                    pageIndex + 1 < PAGE_LIMIT && seenTokens.add((String) next)) {
                return request((String) next, pageIndex + 1);
            }
            return merge();
        }

        Object merge() {
            try {
                List<?> existing = asList(field(historyPage, binding.name("rowsField")));
                Object chatToken = field(historyPage, binding.name("chatTokenField"));
                Object effectiveToken = chatToken != null ? chatToken : fallbackChatToken;
                android.util.Log.i(DIAG_TAG, "merge existingRows=" + existing.size()
                        + " extraRows=" + extraRows.size()
                        + " taskGoals=" + goals.size()
                        + " hasNextToken=" + (effectiveToken != null));

                List<Object> rows = new ArrayList<>(existing);
                Set<String> seen = new HashSet<>();
                for (Object row : existing) {
                    try {
                        Object rawId = field(row, binding.name("threadIdField"));
                        if (rawId instanceof String) {
                            seen.add((String) rawId);
                            Object rawTitle = field(row, binding.name("threadTitleField"));
                            boolean isPinned = false;
                            try { isPinned = Boolean.TRUE.equals(field(row, binding.name("threadPinnedField"))); } catch (Throwable ignored) {}
                            recordChatLinkHistory((String) rawId, rawTitle instanceof String ? (String) rawTitle : null, isPinned);
                        }
                    } catch (Throwable ignored) {}
                }
                for (Object row : extraRows) {
                    try {
                        Object rawId = field(row, binding.name("threadIdField"));
                        if (rawId instanceof String && seen.add((String) rawId)) {
                            insertInHistory(rows, row);
                            Object rawTitle = field(row, binding.name("threadTitleField"));
                            boolean isPinned = false;
                            try { isPinned = Boolean.TRUE.equals(field(row, binding.name("threadPinnedField"))); } catch (Throwable ignored) {}
                            recordChatLinkHistory((String) rawId, rawTitle instanceof String ? (String) rawTitle : null, isPinned);
                        }
                    } catch (Throwable ignored) {}
                }
                for (Object goal : goals) {
                    Object row = buildRow(goal, seen);
                    if (row != null) {
                        insertInHistory(rows, row);
                        try {
                            Object rawId = field(row, binding.name("threadIdField"));
                            Object rawTitle = field(row, binding.name("threadTitleField"));
                            boolean isPinned = false;
                            try { isPinned = Boolean.TRUE.equals(field(row, binding.name("threadPinnedField"))); } catch (Throwable ignored) {}
                            if (rawId instanceof String) {
                                recordChatLinkHistory((String) rawId, rawTitle instanceof String ? (String) rawTitle : null, isPinned);
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                if (rows.size() == existing.size() && effectiveToken == chatToken) return historyPage;
                java.lang.reflect.Constructor<?> page = historyPage.getClass().getDeclaredConstructor(List.class, binding.type("chatTokenClass"));
                page.setAccessible(true);
                return page.newInstance(rows, effectiveToken);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError changed) {
                return historyPage;
            }
        }

        void insertInHistory(List<Object> rows, Object added) throws ReflectiveOperationException {
            boolean pinned = (boolean) field(added, binding.name("threadPinnedField"));
            Object time = field(added, binding.name("threadTimeField"));
            for (int index = 0; index < rows.size(); index++) {
                Object present = rows.get(index);
                boolean alreadyPinned = (boolean) field(present, binding.name("threadPinnedField"));
                Object presentTime = field(present, binding.name("threadTimeField"));
                if ((pinned && !alreadyPinned) || (pinned == alreadyPinned && time != null
                        && (presentTime == null || newer(time, presentTime)))) {
                    rows.add(index, added);
                    return;
                }
            }
            rows.add(added);
        }

        Object buildRow(Object goal, Set<String> seen) throws ReflectiveOperationException {
            List<?> conversations = asList(field(goal, binding.name("goalConversationsField")));
            if (conversations.isEmpty()) return null;
            String id = (String) field(conversations.get(0), binding.name("goalConversationIdField"));
            if (id == null || id.isEmpty() || seen.contains(id)) return null;
            int state = stateOf((int) field(goal, binding.name("goalStatusField")));
            if (!accept(state)) return null;

            Object created = field(goal, binding.name("goalCreatedField"));
            Object updated = field(goal, binding.name("goalUpdatedField"));
            Object when = updated != null ? updated : created;
            Object viewed = field(goal, binding.name("goalSeenField"));
            MessageBuilder thread = new MessageBuilder(binding.type("threadClass"), binding.name("threadDefaultField"));
            Object row = thread.instance;
            int present = 0x10000 | 0x1000 | 0x04 | 0x02 | 0x01;
            set(row, binding.name("threadIdField"), id);
            set(row, binding.name("threadTitleField"), field(goal, binding.name("goalTitleField")));
            set(row, binding.name("threadPinnedField"), field(goal, binding.name("goalPinnedField")));
            set(row, binding.name("threadAgentField"), true);
            set(row, binding.name("threadStateField"), state);
            if (when != null) {
                set(row, binding.name("threadTimeField"), when);
                present |= 0x20;
                if (viewed == null || newer(when, viewed)) {
                    MessageBuilder unread = new MessageBuilder(binding.type("unreadClass"), binding.name("unreadDefaultField"));
                    set(unread.instance, binding.name("unreadPresenceField"), 2);
                    set(unread.instance, binding.name("unreadCountField"), 1L);
                    set(row, binding.name("threadUnreadField"), unread.build());
                    present |= 0x80;
                }
            }
            set(row, binding.name("threadPresenceField"), present);
            seen.add(id);
            return thread.build();
        }

        boolean newer(Object timestamp, Object seen) throws ReflectiveOperationException {
            int compare = Long.compare((long) field(timestamp, binding.name("timestampSecondsField")), (long) field(seen, binding.name("timestampSecondsField")));
            return compare != 0 ? compare > 0 : (int) field(timestamp, binding.name("timestampNanosField")) > (int) field(seen, binding.name("timestampNanosField"));
        }

        boolean accept(int state) {
            switch (filter) {
                case "READY": return state == 4 || state == 1;
                case "NEEDS_ATTENTION": return state == 3 || state == 5;
                case "IN_PROGRESS": return state == 2;
                default: return true;
            }
        }

        void deliver(Object outcome) throws Throwable {
            if (outcome != suspended && finished.compareAndSet(false, true)) call(resume, original, outcome);
        }
    }

    private static int stateOf(int status) {
        switch (status) {
            case 1: case 5: case 6: return 2;
            case 2: return 4;
            case 3: return 5;
            case 4: return 3;
            case 7: return 6;
            default: return 0;
        }
    }

    private static final class MessageBuilder {
        final Object builder;
        final Object instance;

        MessageBuilder(Class<?> type, String defaultField) throws ReflectiveOperationException {
            Object defaults = findField(type, defaultField).get(null);
            builder = type.getMethod("createBuilder").invoke(defaults);
            instance = field(builder, "instance");
        }

        Object build() throws ReflectiveOperationException {
            return builder.getClass().getMethod("build").invoke(builder);
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Field field;
        try {
            field = type.getField(name);
        } catch (NoSuchFieldException missingPublicField) {
            field = type.getDeclaredField(name);
        }
        field.setAccessible(true);
        return field;
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        return findField(owner.getClass(), name).get(owner);
    }

    private static void set(Object owner, String name, Object value) throws ReflectiveOperationException {
        findField(owner.getClass(), name).set(owner, value);
    }

    private static List<?> asList(Object value) {
        return (List<?>) value;
    }

    private static Object call(Method method, Object receiver, Object... args) throws Throwable {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    private static final class Bindings {
        private final ClassLoader loader;
        private final Map<String, String> parts = new HashMap<>();
        Bindings(Object owner, String config) {
            loader = owner.getClass().getClassLoader();
            for (String slot : config.split(",")) {
                int delimiter = slot.indexOf('=');
                parts.put(slot.substring(0, delimiter), slot.substring(delimiter + 1));
            }
        }
        String name(String key) { return parts.get(key); }
        Class<?> type(String key) throws ClassNotFoundException { return Class.forName(name(key), false, loader); }
        Class<?>[] historyParameters() throws ClassNotFoundException {
            String[] names = name("historyParameters").split("\\|");
            Class<?>[] types = new Class<?>[names.length];
            for (int index = 0; index < names.length; index++) types[index] = Class.forName(names[index], false, loader);
            return types;
        }
    }

    private static void recordChatLinkHistory(String id, String title, boolean pinned) {
        try {
            Class<?> cls = Class.forName("app.geminipatch.extension.GeminiChatLink");
            try {
                cls.getMethod("recordHistory", String.class, String.class, boolean.class)
                        .invoke(null, id, title, Boolean.valueOf(pinned));
            } catch (NoSuchMethodException legacy) {
                cls.getMethod("recordHistory", String.class, String.class)
                        .invoke(null, id, title);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // Optional extension may be disabled.
        }
    }
}
