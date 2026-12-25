package com.frostwork.bgenhance.ui.diagnostics;

import android.content.Context;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.diagnostics.DiagnosticsQuery;
import com.frostwork.bgenhance.diagnostics.RecentBehaviorStats;
import com.frostwork.bgenhance.diagnostics.ResidencyDiagnosticsBackend;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Generation-aware asynchronous state owner for application, behavior and Hook diagnostics.
 * The injected callback executor is owned by the caller and is never shut down here.
 */
public final class DiagnosticsViewModel implements AutoCloseable {
    public static final int DEFAULT_UI_PAGE_SIZE = 40;
    public static final int DEFAULT_QUERY_PAGE_SIZE =
            com.frostwork.bgenhance.diagnostics.DiagnosticsRetentionPolicy
                    .DEFAULT_AGGREGATE_ROW_LIMIT;
    private static final int MAX_UI_PAGE_SIZE = 200;
    private static final int MAX_QUERY_PAGE_SIZE =
            com.frostwork.bgenhance.diagnostics.DiagnosticsRetentionPolicy
                    .DEFAULT_AGGREGATE_ROW_LIMIT;
    private static final int MAX_AGGREGATE_ROWS =
            com.frostwork.bgenhance.diagnostics.DiagnosticsRetentionPolicy
                    .MAX_AGGREGATE_SNAPSHOT_ROWS;
    private static final int MAX_HOOK_STATES = 512;

    public enum View {
        APPLICATION,
        BEHAVIOR,
        HOOK_TARGET
    }

    public enum Status {
        IDLE,
        LOADING,
        CONTENT,
        EMPTY,
        ERROR
    }

    public interface Listener {
        void onStateChanged(State state);
    }

    public static final class State {
        public final View view;
        public final Status status;
        public final List<DiagnosticsUiMapper.UiRow> items;
        public final int totalItemCount;
        public final boolean hasMore;
        public final boolean historyTruncated;
        public final boolean refreshing;
        public final String errorCode;
        public final long generation;

        private State(
                View view,
                Status status,
                List<? extends DiagnosticsUiMapper.UiRow> items,
                int totalItemCount,
                boolean hasMore,
                boolean historyTruncated,
                String errorCode,
                long generation) {
            this(view, status, items, totalItemCount, hasMore, historyTruncated,
                    false, errorCode, generation);
        }

        private State(
                View view,
                Status status,
                List<? extends DiagnosticsUiMapper.UiRow> items,
                int totalItemCount,
                boolean hasMore,
                boolean historyTruncated,
                boolean refreshing,
                String errorCode,
                long generation) {
            this.view = view;
            this.status = status;
            this.items = immutableRows(items);
            this.totalItemCount = Math.max(this.items.size(), totalItemCount);
            this.hasMore = hasMore;
            this.historyTruncated = historyTruncated;
            this.refreshing = refreshing;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.generation = generation;
        }

        private static List<DiagnosticsUiMapper.UiRow> immutableRows(
                List<? extends DiagnosticsUiMapper.UiRow> values) {
            if (values == null || values.isEmpty()) return Collections.emptyList();
            return Collections.unmodifiableList(new ArrayList<>(values));
        }
    }

    private final Object lock = new Object();
    private final DiagnosticsDataSource dataSource;
    private final DiagnosticsUiMapper mapper;
    private final Executor callbackExecutor;
    private final int uiPageSize;
    private final int queryPageSize;

    private final ArrayList<DiagnosticsQuery.AggregateRow> aggregateRows = new ArrayList<>();
    private List<DiagnosticsUiMapper.UiRow> allRows = Collections.emptyList();
    private List<DiagnosticsUiMapper.UiRow> filteredRows = Collections.emptyList();
    private String applicationQuery = "";
    private State state = new State(
            View.APPLICATION, Status.IDLE, Collections.emptyList(), 0,
            false, false, false, "", 0L);
    private Listener listener;
    private View selectedView = View.APPLICATION;
    private DiagnosticsDataSource.ManagedApplicationPage managedApplications =
            DiagnosticsDataSource.ManagedApplicationPage.unsupported();
    private DiagnosticsDataSource.UidResolutionPage uidResolutions =
            DiagnosticsDataSource.UidResolutionPage.unsupported();
    private long generation;
    private int visibleLimit;
    private boolean requestInFlight;
    private boolean aggregateComplete;
    private boolean aggregateHistoryTruncated;
    private boolean contentHistoryTruncated;
    private boolean managedApplicationsComplete;
    private boolean uidResolutionComplete;
    private boolean uidResolutionStarted;
    private boolean applicationMappingStarted;
    private boolean closed;

    public static DiagnosticsViewModel create(
            Context context, ResidencyDiagnosticsBackend backend) {
        Context requested = Objects.requireNonNull(context, "context");
        Context applicationContext = requested.getApplicationContext();
        Context stableContext = applicationContext == null ? requested : applicationContext;
        return create(stableContext, backend, stableContext.getMainExecutor());
    }

    public static DiagnosticsViewModel create(
            Context context,
            ResidencyDiagnosticsBackend backend,
            Executor callbackExecutor) {
        Objects.requireNonNull(callbackExecutor, "callbackExecutor");
        return new DiagnosticsViewModel(
                DiagnosticsDataSource.fromBackend(context, backend),
                new DiagnosticsUiMapper(
                        () -> ModuleSettings.getConfigRevision(context),
                        () -> {
                            try {
                                return ModuleSettings.getResidencyPolicy(context).policyRevision();
                            } catch (RuntimeException ignored) {
                                return -1L;
                            }
                        }),
                callbackExecutor,
                DEFAULT_UI_PAGE_SIZE,
                DEFAULT_QUERY_PAGE_SIZE);
    }

    public DiagnosticsViewModel(DiagnosticsDataSource dataSource) {
        this(dataSource, new DiagnosticsUiMapper(), Runnable::run,
                DEFAULT_UI_PAGE_SIZE, DEFAULT_QUERY_PAGE_SIZE);
    }

    public DiagnosticsViewModel(
            DiagnosticsDataSource dataSource,
            DiagnosticsUiMapper mapper,
            Executor callbackExecutor,
            int uiPageSize,
            int queryPageSize) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.callbackExecutor = Objects.requireNonNull(callbackExecutor, "callbackExecutor");
        if (uiPageSize <= 0 || uiPageSize > MAX_UI_PAGE_SIZE) {
            throw new IllegalArgumentException("uiPageSize must be between 1 and 200");
        }
        if (queryPageSize <= 0 || queryPageSize > MAX_QUERY_PAGE_SIZE) {
            throw new IllegalArgumentException("queryPageSize is outside the supported range");
        }
        this.uiPageSize = uiPageSize;
        this.queryPageSize = queryPageSize;
    }

    public void setListener(Listener listener) {
        State snapshot;
        synchronized (lock) {
            if (closed) return;
            this.listener = listener;
            snapshot = state;
        }
        if (listener != null) emit(snapshot);
    }

    public State state() {
        synchronized (lock) {
            return state;
        }
    }

    public void load(View view) {
        loadInternal(view, false);
    }

    public void refresh() {
        View view;
        synchronized (lock) {
            if (closed) return;
            view = selectedView;
        }
        loadInternal(view, false);
    }

    public void refreshSilently() {
        View view;
        synchronized (lock) {
            if (closed) return;
            view = selectedView;
        }
        loadInternal(view, true);
    }

    public void setApplicationQuery(String query) {
        String normalized = query == null ? "" : query.trim();
        State next = null;
        synchronized (lock) {
            if (closed) return;
            if (applicationQuery.equals(normalized)) return;
            applicationQuery = normalized;
            if (selectedView != View.APPLICATION
                    || (state.status != Status.CONTENT && state.status != Status.EMPTY)) {
                return;
            }
            filteredRows = filterRowsLocked(allRows);
            visibleLimit = Math.min(uiPageSize, filteredRows.size());
            next = filteredRows.isEmpty()
                    ? new State(selectedView, Status.EMPTY, Collections.emptyList(), 0,
                            false, contentHistoryTruncated, requestInFlight, "", generation)
                    : contentStateLocked(requestInFlight);
            state = next;
        }
        if (next != null) emit(next);
    }

    private void loadInternal(View view, boolean silent) {
        Objects.requireNonNull(view, "view");
        final long requestGeneration;
        final State pending;
        synchronized (lock) {
            if (closed) return;
            boolean keepVisible = silent
                    && selectedView == view
                    && (state.status == Status.CONTENT || state.status == Status.EMPTY);
            requestGeneration = ++generation;
            selectedView = view;
            requestInFlight = true;
            if (!keepVisible) {
                visibleLimit = uiPageSize;
                allRows = Collections.emptyList();
                filteredRows = Collections.emptyList();
                contentHistoryTruncated = false;
            }
            aggregateRows.clear();
            managedApplications = DiagnosticsDataSource.ManagedApplicationPage.unsupported();
            uidResolutions = DiagnosticsDataSource.UidResolutionPage.unsupported();
            aggregateComplete = false;
            aggregateHistoryTruncated = false;
            managedApplicationsComplete = view != View.APPLICATION;
            uidResolutionComplete = view != View.APPLICATION;
            uidResolutionStarted = false;
            applicationMappingStarted = false;
            pending = keepVisible
                    ? new State(
                            view, state.status, state.items, state.totalItemCount,
                            state.hasMore, state.historyTruncated, true, "", requestGeneration)
                    : new State(
                            view, Status.LOADING, Collections.emptyList(), 0,
                            false, false, false, "", requestGeneration);
            state = pending;
        }
        emit(pending);
        if (view == View.HOOK_TARGET) {
            requestHookStates(requestGeneration);
        } else if (view == View.BEHAVIOR) {
            requestBehaviorStats(requestGeneration);
        } else {
            requestManagedApplications(requestGeneration);
            requestAggregateSnapshot(requestGeneration, view);
        }
    }

    public void loadNextPage() {
        State next;
        synchronized (lock) {
            if (closed || requestInFlight || state.status != Status.CONTENT
                    || !state.hasMore) return;
            visibleLimit = Math.min(filteredRows.size(), visibleLimit + uiPageSize);
            next = contentStateLocked(false);
            state = next;
        }
        emit(next);
    }

    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    @Override
    public void close() {
        boolean closeDataSource;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            generation++;
            requestInFlight = false;
            listener = null;
            aggregateRows.clear();
            allRows = Collections.emptyList();
            filteredRows = Collections.emptyList();
            closeDataSource = true;
        }
        if (closeDataSource) {
            try {
                dataSource.close();
            } catch (RuntimeException ignored) {
                // A UI teardown cannot be failed by optional diagnostics cleanup.
            }
        }
    }

    private void requestAggregateSnapshot(long requestGeneration, View view) {
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, view)) return;
        }
        DiagnosticsQuery.AggregateQuery query = applicationAggregateQuery(0);
        CompletableFuture<DiagnosticsQuery.AggregatePage> future;
        try {
            future = dataSource.queryAggregateSnapshotAsync(query, MAX_AGGREGATE_ROWS);
        } catch (RuntimeException error) {
            finishError(requestGeneration, view, "query_failed");
            return;
        }
        if (future == null) {
            finishError(requestGeneration, view, "query_failed");
            return;
        }
        future.whenComplete((page, failure) ->
                handleAggregateSnapshot(requestGeneration, view, page, failure));
    }

    private void handleAggregateSnapshot(
            long requestGeneration,
            View view,
            DiagnosticsQuery.AggregatePage page,
            Throwable failure) {
        if (failure != null || page == null) {
            finishError(requestGeneration, view, "query_failed");
            return;
        }
        if (page.errorCode != null && !page.errorCode.isEmpty()) {
            finishError(requestGeneration, view, page.errorCode);
            return;
        }

        if (page.hasMore) {
            finishError(requestGeneration, view, "result_limit_exceeded");
            return;
        }
        if (page.items.size() > MAX_AGGREGATE_ROWS) {
            finishError(requestGeneration, view, "result_limit_exceeded");
            return;
        }
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, view)) return;
            aggregateRows.addAll(page.items);
            aggregateHistoryTruncated |= page.historyTruncated;
        }
        finishApplicationAggregateMapping(requestGeneration);
    }

    private void finishApplicationAggregateMapping(long requestGeneration) {
        Set<Integer> observedUids = new LinkedHashSet<>();
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, View.APPLICATION)) return;
            aggregateComplete = true;
            if (uidResolutionStarted) return;
            uidResolutionStarted = true;
            for (DiagnosticsQuery.AggregateRow row : aggregateRows) {
                if (row != null && row.uid >= 0) observedUids.add(row.uid);
            }
        }
        requestUidResolutions(requestGeneration, observedUids);
    }

    private void requestUidResolutions(long requestGeneration, Set<Integer> observedUids) {
        CompletableFuture<DiagnosticsDataSource.UidResolutionPage> future;
        try {
            future = dataSource.resolveUidsAsync(observedUids);
        } catch (RuntimeException error) {
            finishUidResolutions(
                    requestGeneration, DiagnosticsDataSource.UidResolutionPage.unsupported());
            return;
        }
        if (future == null) {
            finishUidResolutions(
                    requestGeneration, DiagnosticsDataSource.UidResolutionPage.unsupported());
            return;
        }
        future.whenComplete((page, failure) -> finishUidResolutions(
                requestGeneration,
                failure != null || page == null || !page.isSuccessful()
                        ? DiagnosticsDataSource.UidResolutionPage.unsupported() : page));
    }

    private void finishUidResolutions(
            long requestGeneration,
            DiagnosticsDataSource.UidResolutionPage page) {
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, View.APPLICATION)) return;
            uidResolutions = page;
            uidResolutionComplete = true;
        }
        tryStartApplicationMapping(requestGeneration);
    }

    private void requestBehaviorStats(long requestGeneration) {
        CompletableFuture<RecentBehaviorStats> future;
        try {
            future = dataSource.queryRecentBehaviorStatsAsync();
        } catch (RuntimeException error) {
            finishError(requestGeneration, View.BEHAVIOR, "query_failed");
            return;
        }
        if (future == null) {
            finishError(requestGeneration, View.BEHAVIOR, "query_failed");
            return;
        }
        future.whenComplete((snapshot, failure) -> {
            if (failure != null || snapshot == null) {
                finishError(requestGeneration, View.BEHAVIOR, "query_failed");
                return;
            }
            if (!snapshot.isSuccessful()) {
                finishError(requestGeneration, View.BEHAVIOR, snapshot.errorCode);
                return;
            }
            List<DiagnosticsUiMapper.BehaviorRow> mapped;
            try {
                mapped = mapper.mapBehaviors(snapshot);
            } catch (RuntimeException error) {
                finishError(requestGeneration, View.BEHAVIOR, "mapping_failed");
                return;
            }
            finishContent(
                    requestGeneration, View.BEHAVIOR, mapped, snapshot.historyTruncated);
        });
    }

    private void requestManagedApplications(long requestGeneration) {
        CompletableFuture<DiagnosticsDataSource.ManagedApplicationPage> future;
        try {
            future = dataSource.queryManagedApplicationsAsync();
        } catch (RuntimeException error) {
            finishError(requestGeneration, View.APPLICATION, "catalog_unavailable");
            return;
        }
        if (future == null) {
            finishError(requestGeneration, View.APPLICATION, "catalog_unavailable");
            return;
        }
        future.whenComplete((page, failure) -> {
            if (failure != null || page == null) {
                finishError(requestGeneration, View.APPLICATION, "catalog_unavailable");
                return;
            }
            if (!page.isSuccessful()) {
                finishError(requestGeneration, View.APPLICATION, page.errorCode);
                return;
            }
            synchronized (lock) {
                if (!isCurrentLocked(requestGeneration, View.APPLICATION)) return;
                managedApplications = page;
                managedApplicationsComplete = true;
            }
            tryStartApplicationMapping(requestGeneration);
        });
    }

    private void tryStartApplicationMapping(long requestGeneration) {
        List<DiagnosticsQuery.AggregateRow> aggregates;
        DiagnosticsDataSource.ManagedApplicationPage applications;
        DiagnosticsDataSource.UidResolutionPage resolutions;
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, View.APPLICATION)
                    || !aggregateComplete
                    || !managedApplicationsComplete
                    || !uidResolutionComplete
                    || applicationMappingStarted) return;
            applicationMappingStarted = true;
            aggregates = new ArrayList<>(aggregateRows);
            applications = managedApplications;
            resolutions = uidResolutions;
        }

        List<DiagnosticsUiMapper.ApplicationRow> mapped;
        try {
            mapped = applications.authoritative
                    ? mapper.mapApplications(applications.items, resolutions, aggregates)
                    : mapper.mapApplications(resolutions, aggregates);
            mapped = sortApplicationsByActivity(mapped);
        } catch (RuntimeException error) {
            finishError(requestGeneration, View.APPLICATION, "mapping_failed");
            return;
        }
        boolean historyTruncated;
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, View.APPLICATION)) return;
            historyTruncated = aggregateHistoryTruncated;
        }
        finishContent(
                requestGeneration, View.APPLICATION, mapped, historyTruncated);
    }

    private static List<DiagnosticsUiMapper.ApplicationRow> sortApplicationsByActivity(
            List<DiagnosticsUiMapper.ApplicationRow> rows) {
        if (rows == null || rows.size() <= 1) return rows;
        ArrayList<DiagnosticsUiMapper.ApplicationRow> sorted = new ArrayList<>(rows);
        sorted.sort((left, right) -> {
            int cmp = Long.compare(right.totals.observed, left.totals.observed);
            if (cmp != 0) return cmp;
            cmp = Long.compare(right.totals.lastAt, left.totals.lastAt);
            if (cmp != 0) return cmp;
            if (left.manageable != right.manageable) return left.manageable ? -1 : 1;
            return left.displayName.compareToIgnoreCase(right.displayName);
        });
        return sorted;
    }

    private void requestHookStates(long requestGeneration) {
        String currentBootId;
        try {
            currentBootId = dataSource.currentBootId();
        } catch (RuntimeException error) {
            finishError(requestGeneration, View.HOOK_TARGET, "query_failed");
            return;
        }
        CompletableFuture<DiagnosticsDataSource.HookStatePage> future;
        try {
            future = dataSource.queryHookStatesAsync(MAX_HOOK_STATES);
        } catch (RuntimeException error) {
            finishError(requestGeneration, View.HOOK_TARGET, "query_failed");
            return;
        }
        if (future == null) {
            finishError(requestGeneration, View.HOOK_TARGET, "query_failed");
            return;
        }
        future.whenComplete((page, failure) -> {
            if (failure != null || page == null) {
                finishError(requestGeneration, View.HOOK_TARGET, "query_failed");
                return;
            }
            if (!page.isSuccessful()) {
                finishError(requestGeneration, View.HOOK_TARGET, page.errorCode);
                return;
            }
            List<DiagnosticsUiMapper.HookTargetRow> mapped;
            try {
                mapped = mapper.mapHookTargets(page, currentBootId);
            } catch (RuntimeException error) {
                finishError(requestGeneration, View.HOOK_TARGET, "mapping_failed");
                return;
            }
            finishContent(requestGeneration, View.HOOK_TARGET, mapped, false);
        });
    }

    private void finishContent(
            long requestGeneration,
            View view,
            List<? extends DiagnosticsUiMapper.UiRow> mapped,
            boolean historyTruncated) {
        State next;
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, view)) return;
            int priorLimit = Math.max(uiPageSize, visibleLimit);
            allRows = immutableRows(mapped);
            filteredRows = filterRowsLocked(allRows);
            contentHistoryTruncated = historyTruncated;
            requestInFlight = false;
            visibleLimit = Math.min(priorLimit, filteredRows.size());
            next = filteredRows.isEmpty()
                    ? new State(view, Status.EMPTY, Collections.emptyList(), 0,
                            false, historyTruncated, false, "", requestGeneration)
                    : contentStateLocked(false);
            state = next;
        }
        emit(next);
    }

    private List<DiagnosticsUiMapper.UiRow> filterRowsLocked(
            List<DiagnosticsUiMapper.UiRow> source) {
        if (selectedView != View.APPLICATION || applicationQuery.isEmpty() || source.isEmpty()) {
            return source;
        }
        String needle = applicationQuery.toLowerCase(Locale.ROOT);
        ArrayList<DiagnosticsUiMapper.UiRow> matched = new ArrayList<>();
        for (DiagnosticsUiMapper.UiRow row : source) {
            if (!(row instanceof DiagnosticsUiMapper.ApplicationRow)) continue;
            if (matchesApplicationQuery((DiagnosticsUiMapper.ApplicationRow) row, needle)) {
                matched.add(row);
            }
        }
        return Collections.unmodifiableList(matched);
    }

    private static boolean matchesApplicationQuery(
            DiagnosticsUiMapper.ApplicationRow row, String needle) {
        if (containsIgnoreCase(row.displayName, needle)
                || containsIgnoreCase(row.packageName, needle)) {
            return true;
        }
        if (row.identityUid >= 0 && String.valueOf(row.identityUid).contains(needle)) {
            return true;
        }
        if (row.userId >= 0 && String.valueOf(row.userId).equals(needle)) {
            return true;
        }
        for (int uid : row.observedUids) {
            if (String.valueOf(uid).contains(needle)) return true;
        }
        for (DiagnosticsDataSource.ResolvedApplication app : row.identityApplications) {
            if (app != null && (containsIgnoreCase(app.displayName, needle)
                    || containsIgnoreCase(app.packageName, needle))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && !value.isEmpty()
                && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private void finishError(long requestGeneration, View view, String requestedErrorCode) {
        State error;
        synchronized (lock) {
            if (!isCurrentLocked(requestGeneration, view)) return;
            requestInFlight = false;
            aggregateRows.clear();
            allRows = Collections.emptyList();
            filteredRows = Collections.emptyList();
            aggregateComplete = false;
            aggregateHistoryTruncated = false;
            contentHistoryTruncated = false;
            managedApplicationsComplete = false;
            uidResolutionComplete = false;
            uidResolutionStarted = false;
            applicationMappingStarted = false;
            String errorCode = normalizeError(requestedErrorCode);
            error = new State(view, Status.ERROR, Collections.emptyList(), 0,
                    false, false, false, errorCode, requestGeneration);
            state = error;
        }
        emit(error);
    }

    private DiagnosticsQuery.AggregateQuery applicationAggregateQuery(int offset) {
        return DiagnosticsQuery.AggregateQuery.builder()
                .limit(queryPageSize)
                .offset(offset)
                .dimension(DiagnosticsQuery.AggregateDimension.APPLICATION)
                .dimension(DiagnosticsQuery.AggregateDimension.BEHAVIOR)
                .dimension(DiagnosticsQuery.AggregateDimension.RESULT)
                .build();
    }

    private State contentStateLocked(boolean refreshing) {
        int count = Math.min(visibleLimit, filteredRows.size());
        return new State(
                selectedView,
                Status.CONTENT,
                filteredRows.subList(0, count),
                filteredRows.size(),
                count < filteredRows.size(),
                contentHistoryTruncated,
                refreshing,
                "",
                generation);
    }

    private boolean isCurrentLocked(long requestGeneration, View view) {
        return !closed
                && requestInFlight
                && generation == requestGeneration
                && selectedView == view;
    }

    private void emit(State expectedState) {
        try {
            callbackExecutor.execute(() -> {
                Listener current;
                synchronized (lock) {
                    if (closed || state != expectedState
                            || generation != expectedState.generation) return;
                    current = listener;
                }
                if (current != null) {
                    try {
                        current.onStateChanged(expectedState);
                    } catch (RuntimeException ignored) {
                        // A rendering callback cannot invalidate the data state.
                    }
                }
            });
        } catch (RuntimeException ignored) {
            // A detached UI executor must not make diagnostics affect module behavior.
        }
    }

    private static List<DiagnosticsUiMapper.UiRow> immutableRows(
            List<? extends DiagnosticsUiMapper.UiRow> values) {
        if (values == null || values.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    private static String normalizeError(String errorCode) {
        if (errorCode == null || errorCode.trim().isEmpty()) return "query_failed";
        return errorCode.trim();
    }
}
