package com.fongmi.android.tv.web.ext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure (Android-free) ordering and dependency resolution for WebHome extensions.
 *
 * <p>This class is a faithful extraction of the matching/dependency/topological-sort logic that
 * previously lived inside {@link WebHomeExtensionRegistry#load}. It operates only on the {@link Node}
 * abstraction and {@code java.util}, so it can be unit tested on a plain JVM without Robolectric.
 *
 * <p>Status and reason strings are preserved verbatim from the original implementation so that the
 * UI snapshot and existing behaviour are unchanged. The registry adapts each {@link WebHomeExtension}
 * to a {@link Node} and maps the {@link Resolution} back to extensions.
 */
public final class WebHomeExtensionResolver {

    private WebHomeExtensionResolver() {
    }

    public interface Node {
        String id();

        int runAtOrder();

        int order();

        List<String> depends();

        boolean matches(String siteKey);

        boolean enabled();

        String version();
    }

    public static final class StatusReason {
        public String status;
        public String reason;

        public StatusReason(String status, String reason) {
            this.status = status == null ? "" : status;
            this.reason = reason == null ? "" : reason;
        }
    }

    public static final class Resolution {
        public final List<Node> ready;
        public final Map<String, StatusReason> states;
        public final int matchedCount;
        public final int readyCount;

        private Resolution(List<Node> ready, Map<String, StatusReason> states, int matchedCount, int readyCount) {
            this.ready = ready;
            this.states = states;
            this.matchedCount = matchedCount;
            this.readyCount = readyCount;
        }
    }

    public static Resolution resolve(List<Node> all, String siteKey) {
        List<Node> deduped = dedupe(all);
        Map<String, Node> allById = mapById(deduped);
        Map<String, StatusReason> states = new LinkedHashMap<>();

        List<Node> matched = new ArrayList<>();
        for (Node node : deduped) {
            if (!node.matches(siteKey)) {
                states.put(node.id(), new StatusReason("unmatched", ""));
            } else if (!node.enabled()) {
                states.put(node.id(), new StatusReason("disabled", ""));
            } else {
                matched.add(node);
                states.put(node.id(), new StatusReason("matched", ""));
            }
        }

        List<Node> ready = resolveDependencies(matched, allById, states);
        for (Node node : ready) states.put(node.id(), new StatusReason("ready", ""));
        return new Resolution(ready, states, matched.size(), ready.size());
    }

    private static List<Node> resolveDependencies(List<Node> input, Map<String, Node> allById, Map<String, StatusReason> states) {
        List<Node> active = dedupe(input);
        Map<String, Node> selected = mapById(active);
        boolean changed;
        do {
            changed = false;
            List<Node> removed = new ArrayList<>();
            for (Node node : active) {
                String reason = dependencyFailure(node, selected, allById, states);
                if (isEmpty(reason)) continue;
                states.put(node.id(), new StatusReason("skipped", reason));
                removed.add(node);
                changed = true;
            }
            active.removeAll(removed);
            selected = mapById(active);
        } while (changed);
        return topoSort(active, selected, states);
    }

    private static String dependencyFailure(Node node, Map<String, Node> selected, Map<String, Node> allById, Map<String, StatusReason> states) {
        for (String spec : node.depends()) {
            String id = dependencyId(spec);
            Node dependency = selected.get(id);
            if (dependency == null) return dependencyReason(id, allById, states);
            if (dependency.runAtOrder() > node.runAtOrder()) return "依赖注入时机更晚: " + id;
            if (!acceptsDependency(dependency.version(), spec)) return "依赖版本不满足: " + spec;
        }
        return "";
    }

    private static String dependencyReason(String id, Map<String, Node> allById, Map<String, StatusReason> states) {
        Node node = allById.get(id);
        if (node == null) return "缺少依赖: " + id;
        if (!node.enabled()) return "依赖未启用: " + id;
        StatusReason state = states.get(id);
        if (state != null && "unmatched".equals(state.status)) return "依赖未匹配当前站点: " + id;
        return "依赖不可用: " + id;
    }

    private static List<Node> topoSort(List<Node> input, Map<String, Node> selected, Map<String, StatusReason> states) {
        List<Node> sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingInt(Node::runAtOrder).thenComparingInt(Node::order));
        List<Node> result = new ArrayList<>();
        Set<String> visiting = new HashSet<>();
        Set<String> visited = new HashSet<>();
        for (Node node : sorted) if (!visit(node, selected, states, visiting, visited, result)) return sorted;
        return result;
    }

    private static boolean visit(Node node, Map<String, Node> selected, Map<String, StatusReason> states, Set<String> visiting, Set<String> visited, List<Node> result) {
        String id = node.id();
        if (visited.contains(id)) return true;
        if (!visiting.add(id)) {
            states.put(id, new StatusReason("skipped", "依赖存在循环"));
            return false;
        }
        for (String spec : node.depends()) {
            Node dependency = selected.get(dependencyId(spec));
            if (dependency != null && !visit(dependency, selected, states, visiting, visited, result)) return false;
        }
        visiting.remove(id);
        visited.add(id);
        if (!result.contains(node)) result.add(node);
        return true;
    }

    private static List<Node> dedupe(List<Node> nodes) {
        LinkedHashMap<String, Node> map = new LinkedHashMap<>();
        for (Node node : nodes) if (node != null) map.put(node.id(), node);
        return new ArrayList<>(map.values());
    }

    private static Map<String, Node> mapById(List<Node> nodes) {
        Map<String, Node> map = new HashMap<>();
        for (Node node : nodes) map.put(node.id(), node);
        return map;
    }

    static String dependencyId(String dependency) {
        int index = dependency.indexOf('@');
        return (index == -1 ? dependency : dependency.substring(0, index)).trim();
    }

    static boolean acceptsDependency(String dependencyVersion, String spec) {
        int index = spec.indexOf('@');
        if (index == -1) return true;
        String constraint = spec.substring(index + 1).trim();
        if (isEmpty(constraint)) return true;
        return matchVersion(dependencyVersion, constraint);
    }

    private static boolean matchVersion(String version, String constraint) {
        if (isEmpty(version)) return false;
        String op = constraint.startsWith(">=") || constraint.startsWith("<=") ? constraint.substring(0, 2) : constraint.startsWith(">") || constraint.startsWith("<") || constraint.startsWith("=") ? constraint.substring(0, 1) : "=";
        String target = constraint.substring(op.length()).trim();
        int compare = compareVersion(version, target);
        return switch (op) {
            case ">=" -> compare >= 0;
            case ">" -> compare > 0;
            case "<=" -> compare <= 0;
            case "<" -> compare < 0;
            default -> compare == 0;
        };
    }

    private static int compareVersion(String left, String right) {
        String[] a = left.split("[.-]");
        String[] b = right.split("[.-]");
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            String x = i < a.length ? a[i] : "0";
            String y = i < b.length ? b[i] : "0";
            int value = comparePart(x, y);
            if (value != 0) return value;
        }
        return 0;
    }

    private static int comparePart(String left, String right) {
        try {
            return Integer.compare(Integer.parseInt(left), Integer.parseInt(right));
        } catch (NumberFormatException ignored) {
            return left.compareTo(right);
        }
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }
}
