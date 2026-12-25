package com.frostwork.bgenhance.ui.diagnostics;

import android.content.Context;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.diagnostics.BehaviorDetailStats;
import com.frostwork.bgenhance.diagnostics.DiagnosticsHookState;
import com.frostwork.bgenhance.diagnostics.ResidencyDiagnosticsBackend;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Generation-aware asynchronous state owner for one diagnostics behavior drill-down. */
public final class DiagnosticsBehaviorDetailViewModel implements AutoCloseable {
    private static final int MAX_HOOK_STATES = 256;

    public enum Status {
        IDLE,
        LOADING,
        CONTENT,
        ERROR
    }

    public interface Listener {
        void onStateChanged(State state);
    }

    public static final class State {
        public final DiagnosticsBehavior behavior;
        public final Status status;
        public final List<DiagnosticsUiMapper.BehaviorDetailRow> items;
        public final DiagnosticsUiMapper.Metrics totals;
        public final boolean historyTruncated;
        public final boolean refreshing;
        public final String errorCode;
        public final long generation;

        private State(
                DiagnosticsBehavior behavior,
                Status status,
                List<DiagnosticsUiMapper.BehaviorDetailRow> items,
                DiagnosticsUiMapper.Metrics totals,
                boolean historyTruncated,
                boolean refreshing,
                String errorCode,
                long generation) {
            this.behavior = behavior;
            this.status = status;
            this.items = items == null || items.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(items));
            this.totals = totals == null ? DiagnosticsUiMapper.emptyMetrics() : totals;
            this.historyTruncated = historyTruncated;
            this.refreshing = refreshing;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.generation = generation;
        }
    }

    private final Object lock = new Object();
    private final DiagnosticsBehavior behavior;
    private final DiagnosticsDataSource dataSource;
    private final DiagnosticsUiMapper mapper;
    private final Executor callbackExecutor;

    private State state;
    private Listener listener;
    private long generation;
    private boolean closed;

    public static DiagnosticsBehaviorDetailViewModel create(
            Context context,
            ResidencyDiagnosticsBackend backend,
            DiagnosticsBehavior behavior) {
        Context requested = Objects.requireNonNull(context, "context");
        Context applicationContext = requested.getApplicationContext();
        Context stableContext = applicationContext == null ? requested : applicationContext;
        return new DiagnosticsBehaviorDetailViewModel(
                behavior,
                DiagnosticsDataSource.fromBackend(stableContext, backend),
                new DiagnosticsUiMapper(),
                stableContext.getMainExecutor());
    }

    public DiagnosticsBehaviorDetailViewModel(
            DiagnosticsBehavior behavior,
            DiagnosticsDataSource dataSource,
            DiagnosticsUiMapper mapper,
            Executor callbackExecutor) {
        this.behavior = Objects.requireNonNull(behavior, "behavior");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.callbackExecutor = Objects.requireNonNull(callbackExecutor, "callbackExecutor");
        state = new State(
                behavior, Status.IDLE, Collections.emptyList(), null,
                false, false, "", 0L);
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

    public void load() {
        loadInternal(false);
    }

    public void refresh() {
        loadInternal(false);
    }

    public void refreshSilently() {
        loadInternal(true);
    }

    private void loadInternal(boolean silent) {
        final long requestGeneration;
        final State pending;
        synchronized (lock) {
            if (closed) return;
            requestGeneration = ++generation;
            boolean keepContent = silent && state.status == Status.CONTENT;
            pending = keepContent
                    ? new State(
                            behavior, Status.CONTENT, state.items, state.totals,
                            state.historyTruncated, true, "", requestGeneration)
                    : new State(
                            behavior, Status.LOADING, Collections.emptyList(), null,
                            false, false, "", requestGeneration);
            state = pending;
        }
        emit(pending);

        CompletableFuture<BehaviorDetailStats> statsFuture;
        try {
            statsFuture = dataSource.queryBehaviorDetailsAsync(behavior);
        } catch (RuntimeException error) {
            finishError(requestGeneration, "query_failed");
            return;
        }
        if (statsFuture == null) {
            finishError(requestGeneration, "query_failed");
            return;
        }

        CompletableFuture<Set<String>> notApplicableFuture = loadNotApplicableFeaturesAsync();
        statsFuture.whenComplete((snapshot, failure) -> {
            if (failure != null || snapshot == null) {
                finishError(requestGeneration, "query_failed");
                return;
            }
            if (!snapshot.isSuccessful()) {
                finishError(requestGeneration, snapshot.errorCode);
                return;
            }
            notApplicableFuture.whenComplete((hiddenFeatures, ignored) -> {
                List<DiagnosticsUiMapper.BehaviorDetailRow> rows;
                try {
                    rows = mapper.mapBehaviorDetails(
                            behavior,
                            snapshot,
                            hiddenFeatures == null ? Collections.emptySet() : hiddenFeatures);
                } catch (RuntimeException error) {
                    finishError(requestGeneration, "mapping_failed");
                    return;
                }
                DiagnosticsUiMapper.Metrics totals = DiagnosticsUiMapper.sumDetailMetrics(rows);
                finishContent(
                        requestGeneration, rows, totals, snapshot.historyTruncated);
            });
        });
    }

    private CompletableFuture<Set<String>> loadNotApplicableFeaturesAsync() {
        String currentBootId;
        CompletableFuture<DiagnosticsDataSource.HookStatePage> hookFuture;
        try {
            currentBootId = dataSource.currentBootId();
            if (currentBootId == null || currentBootId.trim().isEmpty()) {
                return CompletableFuture.completedFuture(Collections.emptySet());
            }
            hookFuture = dataSource.queryHookStatesAsync(MAX_HOOK_STATES);
        } catch (RuntimeException ignored) {
            return CompletableFuture.completedFuture(Collections.emptySet());
        }
        if (hookFuture == null) {
            return CompletableFuture.completedFuture(Collections.emptySet());
        }
        String expectedBoot = currentBootId.trim();
        return hookFuture.handle((page, failure) -> {
            if (failure != null || page == null || !page.isSuccessful() || page.items.isEmpty()) {
                return Collections.emptySet();
            }
            Set<String> installedTargets = new HashSet<>();
            Set<String> notApplicableTargets = new HashSet<>();
            Set<String> notApplicableFeatures = new HashSet<>();
            for (DiagnosticsHookState row : page.items) {
                if (row == null || !expectedBoot.equals(row.bootId)) continue;
                String status = row.installStatus == null ? "" : row.installStatus;
                if (status.startsWith("INSTALLED")) {
                    installedTargets.add(row.hookTargetId);
                } else if (status.startsWith("NOT_APPLICABLE")) {
                    notApplicableTargets.add(row.hookTargetId);
                    if (row.featureId != null && !row.featureId.isEmpty()) {
                        notApplicableFeatures.add(row.featureId);
                    }
                }
            }
            notApplicableTargets.removeAll(installedTargets);
            for (String target : notApplicableTargets) {
                for (com.frostwork.bgenhance.ui.FeatureCatalog.FeatureSpec spec
                        : com.frostwork.bgenhance.ui.FeatureCatalog.all()) {
                    if (target.equals(spec.hookTargetId)) {
                        notApplicableFeatures.add(spec.featureId);
                    }
                }
            }
            return notApplicableFeatures;
        });
    }

    private void finishContent(
            long requestGeneration,
            List<DiagnosticsUiMapper.BehaviorDetailRow> rows,
            DiagnosticsUiMapper.Metrics totals,
            boolean historyTruncated) {
        State content;
        synchronized (lock) {
            if (closed || requestGeneration != generation) return;
            content = new State(
                    behavior, Status.CONTENT, rows, totals,
                    historyTruncated, false, "", requestGeneration);
            state = content;
        }
        emit(content);
    }

    private void finishError(long requestGeneration, String requestedErrorCode) {
        State error;
        synchronized (lock) {
            if (closed || requestGeneration != generation) return;
            String code = requestedErrorCode == null || requestedErrorCode.trim().isEmpty()
                    ? "query_failed" : requestedErrorCode.trim();
            error = new State(
                    behavior, Status.ERROR, Collections.emptyList(), null,
                    false, false, code, requestGeneration);
            state = error;
        }
        emit(error);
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
                        // A rendering callback cannot invalidate diagnostics state.
                    }
                }
            });
        } catch (RuntimeException ignored) {
            // A detached UI executor must not break background diagnostics.
        }
    }

    @Override
    public void close() {
        boolean shouldClose;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            generation++;
            listener = null;
            shouldClose = true;
        }
        if (shouldClose) {
            try {
                dataSource.close();
            } catch (RuntimeException ignored) {
                // UI teardown cannot fail on optional diagnostics cleanup.
            }
        }
    }
}
