// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.space;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A pure estimate. There is no path, IO, delete callback or mutation in this class.
 * The caller must supply unique files AND all output directories (including implicit
 * parents), after selection and conflict checks. One group = one intact top-level
 * subtree. Never take credit for deleting the archive or replacing existing files.
 */
public final class BridgePlanner {
    public static final int MAX_ENTRIES = 100_000;
    public static final int EXACT_GROUPS = 14;
    private BridgePlanner() {}

    public enum Stage {
        /** Output is written once; no second payload at publication. */
        DIRECT,
        /** One duplicate of the largest file may exist temporarily. */
        EXTRA_LARGEST,
        /** One duplicate of the entire tree may exist temporarily. */
        EXTRA_TREE,
        /** Includes unknown providers and unmodelled caches on other volumes. */
        UNKNOWN
    }
    public enum Route { EMPTY, PRIMARY, OTHER, SPLIT, SUBSET, NO_FIT, UNKNOWN }
    public enum Reason {
        NONE, INCOMPLETE_LISTING, UNCHECKED_CONFLICTS, UNKNOWN_SIZE_OR_GROUP,
        UNVERIFIED_PRIMARY, TOO_MANY_NODES, ARITHMETIC_OVERFLOW
    }
    public enum SplitSearch { NOT_NEEDED, EXACT, HEURISTIC }

    public static final class Entry {
        public final int group;
        public final long bytes;
        public final boolean directory;
        public Entry(int group, long bytes, boolean directory) {
            this.group = group;
            this.bytes = bytes;
            this.directory = directory;
        }
    }

    /**
     * available is current usable (not total free or reclaimable) bytes for this app.
     * perNode is the caller's overhead estimate per file/directory, >= one block.
     * fixedScratch includes known source copies, caches, working data, journals,
     * separate staging directory costs etc. on THIS volume only (before reserve).
     * If another volume is needed but not budgeted independently, use UNKNOWN.
     * The caller is responsible for verifying the actual IO strategy and volume ID.
     */
    public static final class Volume {
        public final String id;
        public final long available, block, perNode, fixedScratch, reserve;
        public final Stage stage;
        public Volume(String id, long available, long block, long perNode,
                      long fixedScratch, long reserve, Stage stage) {
            this.id = id;
            this.available = available;
            this.block = block;
            this.perNode = perNode;
            this.fixedScratch = fixedScratch;
            this.reserve = reserve;
            this.stage = stage;
        }
        private boolean known() {
            return id != null && !id.trim().isEmpty() && available >= 0 && block > 0
                && perNode >= block && fixedScratch >= 0 && reserve >= 0
                && stage != null && stage != Stage.UNKNOWN;
        }
    }

    /** Incremental demand, not total disk capacity. All fields except nodes are bytes. */
    public static final class Quote {
        public final int nodes;
        public final long allocated, metadata, largest, extra, fixed, reserve, required, shortfall;
        private Quote(Volume v, Load x) {
            nodes = x.nodes;
            allocated = x.data;
            metadata = x.overhead;
            largest = x.maxFile;
            long tree = add(allocated, metadata);
            extra = v.stage == Stage.EXTRA_TREE ? tree :
                v.stage == Stage.EXTRA_LARGEST ? x.maxStaged : 0;
            fixed = rounded(v.fixedScratch, v.block);
            reserve = v.reserve;
            required = add(add(tree, extra), add(fixed, reserve));
            shortfall = Math.max(0L, required - v.available);
        }
        public boolean fits() { return shortfall == 0; }
    }

    /**
     * Nullable quotes: no estimate if unknown / not assigned to a volume.
     * NO_FIT is scoped to eligible volumes and whole groups. SUBSET is only
     * a suggestion, never authority to extract or discard the remaining groups.
     */
    public static final class Plan {
        public final Route route;
        public final Reason reason;
        public final SplitSearch splitSearch;
        public final Quote primaryAll, otherAll, primaryAssigned, otherAssigned;
        public final List<Integer> primaryGroups, otherGroups, deferredGroups;
        private Plan(Route route, Reason reason, SplitSearch search,
                     Quote primaryAll, Quote otherAll, Quote primary, Quote other,
                     List<Integer> a, List<Integer> b, List<Integer> deferred) {
            this.route = route;
            this.reason = reason;
            this.splitSearch = search;
            this.primaryAll = primaryAll;
            this.otherAll = otherAll;
            this.primaryAssigned = primary;
            this.otherAssigned = other;
            this.primaryGroups = immutable(a);
            this.otherGroups = immutable(b);
            this.deferredGroups = immutable(deferred);
        }
        private static List<Integer> immutable(List<Integer> ids) {
            return Collections.unmodifiableList(new ArrayList<>(ids));
        }
        private static Plan empty(Route route, Reason reason) {
            List<Integer> none = Collections.emptyList();
            return new Plan(route, reason, SplitSearch.NOT_NEEDED, null, null,
                            null, null, none, none, none);
        }
    }

    /** other may be null. Distinct volume IDs alone are not proof of separate budgets. */
    public static Plan plan(List<Entry> entries, boolean completeListing,
                            boolean checkedConflicts, Volume primary, Volume other,
                            boolean provenDistinct) {
        if (!completeListing || entries == null)
            return Plan.empty(Route.UNKNOWN, Reason.INCOMPLETE_LISTING);
        if (entries.size() > MAX_ENTRIES)
            return Plan.empty(Route.UNKNOWN, Reason.TOO_MANY_NODES);
        if (entries.isEmpty()) return Plan.empty(Route.EMPTY, Reason.NONE);
        if (!checkedConflicts) return Plan.empty(Route.UNKNOWN, Reason.UNCHECKED_CONFLICTS);
        if (primary == null || !primary.known())
            return Plan.empty(Route.UNKNOWN, Reason.UNVERIFIED_PRIMARY);
        Volume secondary = provenDistinct && other != null && other.known()
                && !primary.id.equals(other.id) ? other : null;
        try {
            return compute(entries, primary, secondary);
        } catch (ArithmeticException overflow) {
            return Plan.empty(Route.UNKNOWN, Reason.ARITHMETIC_OVERFLOW);
        }
    }

    private static long add(long a, long b) { return Math.addExact(a, b); }
    private static long rounded(long bytes, long block) {
        long remainder = bytes % block;
        return remainder == 0L ? bytes : add(bytes, block - remainder);
    }

    private static final class Load {
        final int nodes;
        final long data, overhead, maxFile, maxStaged;
        static final Load ZERO = new Load(0, 0, 0, 0, 0);
        Load(int n, long d, long o, long m, long s) {
            nodes = n; data = d; overhead = o; maxFile = m; maxStaged = s;
        }
        static Load node(Volume v, Entry e) {
            long payload = rounded(e.bytes, v.block);
            long meta = rounded(v.perNode, v.block);
            return new Load(1, payload, meta, payload, e.directory ? 0 : add(payload, meta));
        }
        Load plus(Load x) {
            return new Load(nodes + x.nodes, add(data, x.data), add(overhead, x.overhead),
                            Math.max(maxFile, x.maxFile), Math.max(maxStaged, x.maxStaged));
        }
    }
    private static final class Group {
        final int id;
        Load a = Load.ZERO, b = Load.ZERO;
        Group(int id) { this.id = id; }
        long primaryCost() { return add(a.data, a.overhead); }
    }

    private static Plan compute(List<Entry> entries, Volume a, Volume b) {
        Map<Integer, Group> byId = new LinkedHashMap<>();
        Load left = Load.ZERO, right = Load.ZERO;
        for (Entry e : entries) {
            if (e == null || e.group < 0 || e.bytes < 0 || (e.directory && e.bytes != 0))
                return Plan.empty(Route.UNKNOWN, Reason.UNKNOWN_SIZE_OR_GROUP);
            Group g = byId.get(e.group);
            if (g == null) {
                g = new Group(e.group);
                byId.put(e.group, g);
            }
            Load one = Load.node(a, e);
            g.a = g.a.plus(one);
            left = left.plus(one);
            if (b != null) {
                Load two = Load.node(b, e);
                g.b = g.b.plus(two);
                right = right.plus(two);
            }
        }
        Quote qa = new Quote(a, left);
        Quote qb = b == null ? null : new Quote(b, right);
        List<Integer> none = Collections.emptyList();
        List<Integer> all = new ArrayList<>(byId.keySet());
        if (qa.fits())
            return new Plan(Route.PRIMARY, Reason.NONE, SplitSearch.NOT_NEEDED,
                            qa, qb, qa, null, all, none, none);
        if (qb != null && qb.fits())
            return new Plan(Route.OTHER, Reason.NONE, SplitSearch.NOT_NEEDED,
                            qa, qb, null, qb, none, all, none);

        List<Group> groups = new ArrayList<>(byId.values());
        Comparator<Group> cost = Comparator.comparingLong(Group::primaryCost)
                                           .thenComparingInt(g -> g.id);
        SplitSearch searched = SplitSearch.NOT_NEEDED;
        if (b != null && groups.size() > 1) {
            groups.sort(cost.reversed());
            searched = groups.size() <= EXACT_GROUPS ? SplitSearch.EXACT : SplitSearch.HEURISTIC;
            boolean[] onA = new boolean[groups.size()];
            boolean full = searched == SplitSearch.EXACT
                ? partition(groups, a, b, 0, Load.ZERO, Load.ZERO, onA)
                : greedy(groups, a, b, onA);
            if (full) return assign(groups, a, b, qa, qb, searched, onA, false);
        }
        // Explicit partial alternative. Greedy, not a claim of optimality.
        groups.sort(cost);
        return assign(groups, a, b, qa, qb, searched, null, true);
    }

    private static boolean partition(List<Group> groups, Volume a, Volume b, int index,
                                     Load left, Load right, boolean[] onA) {
        if (index == groups.size()) return true;
        Group g = groups.get(index);
        Load x = left.plus(g.a);
        onA[index] = true;
        if (new Quote(a, x).fits() &&
                partition(groups, a, b, index + 1, x, right, onA)) return true;
        Load y = right.plus(g.b);
        onA[index] = false;
        return new Quote(b, y).fits() &&
            partition(groups, a, b, index + 1, left, y, onA);
    }

    private static boolean greedy(List<Group> groups, Volume a, Volume b, boolean[] onA) {
        Load left = Load.ZERO, right = Load.ZERO;
        for (int i = 0; i < groups.size(); i++) {
            Group g = groups.get(i);
            Load x = left.plus(g.a);
            if (new Quote(a, x).fits()) {
                onA[i] = true;
                left = x;
            } else {
                right = right.plus(g.b);
                if (!new Quote(b, right).fits()) return false;
            }
        }
        return true;
    }

    private static Plan assign(List<Group> groups, Volume a, Volume b, Quote qa, Quote qb,
                               SplitSearch search, boolean[] onA, boolean partial) {
        List<Integer> idsA = new ArrayList<>(), idsB = new ArrayList<>(), skip = new ArrayList<>();
        Load left = Load.ZERO, right = Load.ZERO;
        for (int i = 0; i < groups.size(); i++) {
            Group g = groups.get(i);
            Load x = left.plus(g.a);
            if ((partial || onA[i]) && new Quote(a, x).fits()) {
                idsA.add(g.id);
                left = x;
                continue;
            }
            if (b != null && (partial || !onA[i])) {
                Load y = right.plus(g.b);
                if (new Quote(b, y).fits()) {
                    idsB.add(g.id);
                    right = y;
                    continue;
                }
            }
            skip.add(g.id);
        }
        Route route = skip.isEmpty() ? Route.SPLIT :
                idsA.isEmpty() && idsB.isEmpty() ? Route.NO_FIT : Route.SUBSET;
        return new Plan(route, Reason.NONE, search, qa, qb,
                        idsA.isEmpty() ? null : new Quote(a, left),
                        idsB.isEmpty() ? null : new Quote(b, right), idsA, idsB, skip);
    }
}
