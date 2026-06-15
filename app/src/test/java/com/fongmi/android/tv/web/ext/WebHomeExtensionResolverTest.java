package com.fongmi.android.tv.web.ext;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.Node;
import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.Resolution;
import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.StatusReason;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure JVM unit tests for {@link WebHomeExtensionResolver}.
 *
 * <p>These lock in the matching/dependency/topological-sort behaviour that was extracted from
 * {@code WebHomeExtensionRegistry}. Status and reason strings must stay byte-for-byte identical to
 * the legacy implementation, so each test asserts the exact strings.
 */
public class WebHomeExtensionResolverTest {

    private static final String SITE = "site";

    private static final int RUN_AT_START = 0;
    private static final int RUN_AT_END = 1;
    private static final int RUN_AT_IDLE = 2;

    @Test
    public void ordering_dependencyBeforeDependent_andCounts() {
        FakeNode b = node("B").runAt(RUN_AT_START).order(0);
        FakeNode a = node("A").runAt(RUN_AT_END).order(1).depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals(Arrays.asList("B", "A"), ids(r.ready));
        assertEquals(2, r.matchedCount);
        assertEquals(2, r.readyCount);
        assertEquals("ready", r.states.get("B").status);
        assertEquals("ready", r.states.get("A").status);
    }

    @Test
    public void presentEnabledDependency_isNotMislabeledUnavailable() {
        FakeNode b = node("B").order(0);
        FakeNode a = node("A").order(1).depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("ready", r.states.get("A").status);
        assertEquals("", r.states.get("A").reason);
        assertTrue(ids(r.ready).contains("A"));
        assertEquals(2, r.readyCount);
    }

    @Test
    public void missingDependency_isSkippedWithMissingReason() {
        FakeNode a = node("A").depends("C");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a), SITE);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("缺少依赖: C", r.states.get("A").reason);
        assertTrue(r.ready.isEmpty());
        assertEquals(1, r.matchedCount);
        assertEquals(0, r.readyCount);
    }

    @Test
    public void disabledDependency_isSkippedWithDisabledReason() {
        FakeNode b = node("B").enabled(false);
        FakeNode a = node("A").depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("disabled", r.states.get("B").status);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("依赖未启用: B", r.states.get("A").reason);
        assertEquals(0, r.readyCount);
    }

    @Test
    public void unmatchedDependency_isSkippedWithUnmatchedReason() {
        FakeNode b = node("B").matches(false);
        FakeNode a = node("A").depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("unmatched", r.states.get("B").status);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("依赖未匹配当前站点: B", r.states.get("A").reason);
        assertEquals(0, r.readyCount);
    }

    @Test
    public void dependencyWithLaterRunAt_isSkipped() {
        FakeNode b = node("B").runAt(RUN_AT_END);
        FakeNode a = node("A").runAt(RUN_AT_START).depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("依赖注入时机更晚: B", r.states.get("A").reason);
        assertEquals("ready", r.states.get("B").status);
        assertEquals(Arrays.asList("B"), ids(r.ready));
        assertEquals(2, r.matchedCount);
        assertEquals(1, r.readyCount);
    }

    @Test
    public void versionConstraintUnsatisfied_isSkipped() {
        FakeNode b = node("B").version("1.0");
        FakeNode a = node("A").depends("B@>=2.0");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("依赖版本不满足: B@>=2.0", r.states.get("A").reason);
        assertEquals(1, r.readyCount);
    }

    @Test
    public void versionConstraintSatisfied_isReady() {
        FakeNode b = node("B").version("2.0");
        FakeNode a = node("A").depends("B@>=2.0");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("ready", r.states.get("A").status);
        assertEquals(2, r.readyCount);
    }

    /**
     * A depends B, B depends absent C. B fails first (missing dep), which cascades to A: B is now
     * present + enabled + matched yet no longer selected, so A reports the "依赖不可用" fallback. This
     * is exactly the case the concurrency bug used to corrupt; the pure resolver computes it from
     * local state so it stays correct.
     */
    @Test
    public void cascadedUnavailableDependency_usesUnavailableFallback() {
        // C is intentionally absent from the input so B fails with "缺少依赖".
        FakeNode b = node("B").depends("C");
        FakeNode a = node("A").depends("B");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals("skipped", r.states.get("B").status);
        assertEquals("缺少依赖: C", r.states.get("B").reason);
        assertEquals("skipped", r.states.get("A").status);
        assertEquals("依赖不可用: B", r.states.get("A").reason);
        assertTrue(r.ready.isEmpty());
        assertEquals(2, r.matchedCount);
        assertEquals(0, r.readyCount);
    }

    /**
     * Legacy behaviour: a dependency cycle is detected during the topological sort, but the sort
     * then falls back to returning the full (run-at ordered) input, and the registry's final pass
     * overwrites every returned node's status with "ready". So both A and B end up ready and
     * injected. This test pins that pre-existing behaviour so the refactor does not change it.
     */
    @Test
    public void dependencyCycle_fallsBackToReady_matchesLegacyBehaviour() {
        FakeNode a = node("A").order(0).depends("B");
        FakeNode b = node("B").order(1).depends("A");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b), SITE);
        assertEquals(2, r.readyCount);
        assertEquals(2, ids(r.ready).size());
        assertTrue(ids(r.ready).contains("A"));
        assertTrue(ids(r.ready).contains("B"));
        assertEquals("ready", r.states.get("A").status);
        assertEquals("ready", r.states.get("B").status);
    }

    @Test
    public void unmatchedAndDisabledTopLevel_areClassifiedNotReady() {
        FakeNode a = node("A").matches(false);
        FakeNode b = node("B").enabled(false);
        FakeNode c = node("C");
        Resolution r = WebHomeExtensionResolver.resolve(Arrays.asList(a, b, c), SITE);
        assertEquals("unmatched", r.states.get("A").status);
        assertEquals("disabled", r.states.get("B").status);
        assertEquals("ready", r.states.get("C").status);
        assertEquals(1, r.matchedCount);
        assertEquals(1, r.readyCount);
    }

    private static List<String> ids(List<Node> nodes) {
        List<String> result = new ArrayList<>();
        for (Node node : nodes) result.add(node.id());
        return result;
    }

    private static FakeNode node(String id) {
        return new FakeNode(id);
    }

    private static final class FakeNode implements Node {
        private final String id;
        private int runAtOrder = RUN_AT_END;
        private int order;
        private List<String> depends = new ArrayList<>();
        private boolean matches = true;
        private boolean enabled = true;
        private String version = "";

        private FakeNode(String id) {
            this.id = id;
        }

        private FakeNode runAt(int runAtOrder) {
            this.runAtOrder = runAtOrder;
            return this;
        }

        private FakeNode order(int order) {
            this.order = order;
            return this;
        }

        private FakeNode depends(String... depends) {
            this.depends = Arrays.asList(depends);
            return this;
        }

        private FakeNode matches(boolean matches) {
            this.matches = matches;
            return this;
        }

        private FakeNode enabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        private FakeNode version(String version) {
            this.version = version;
            return this;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public int runAtOrder() {
            return runAtOrder;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public List<String> depends() {
            return depends;
        }

        @Override
        public boolean matches(String siteKey) {
            return matches;
        }

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public String version() {
            return version;
        }
    }
}
