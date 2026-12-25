package com.frostwork.bgenhance.ui.residency;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** Owns asynchronous loading, filtering and incremental list state for residency apps. */
public final class ResidencyAppsViewModel implements AutoCloseable {
    private static final int PAGE_SIZE = 40;

    public enum Status {
        LOADING,
        CONTENT,
        EMPTY,
        ERROR
    }

    public interface Listener {
        void onStateChanged(State state);
    }

    public static final class State {
        private final Status status;
        private final List<ResidencyAppItem> items;
        private final int filteredCount;
        private final boolean hasMore;
        private final boolean refreshing;

        private State(
                Status status,
                List<ResidencyAppItem> items,
                int filteredCount,
                boolean hasMore,
                boolean refreshing) {
            this.status = status;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.filteredCount = filteredCount;
            this.hasMore = hasMore;
            this.refreshing = refreshing;
        }

        public Status status() { return status; }
        public List<ResidencyAppItem> items() { return items; }
        public int filteredCount() { return filteredCount; }
        public boolean hasMore() { return hasMore; }
        public boolean refreshing() { return refreshing; }
    }

    private final ResidencyAppCatalog.Source source;
    private final ResidencyAppCatalog catalog;
    private final Handler mainHandler;
    private final ExecutorService executor;
    private List<ResidencyAppItem> loadedItems = Collections.emptyList();
    private boolean loadedIncludesSystemApps;
    private ResidencyAppFilter.ModeFilter modeFilter = ResidencyAppFilter.ModeFilter.ALL;
    private ResidencyAppFilter.StatusFilter statusFilter = ResidencyAppFilter.StatusFilter.ALL;
    private String query = "";
    private boolean showSystemApps;
    private int visibleLimit = PAGE_SIZE;
    private int generation;
    private boolean loading;
    private boolean hasLoaded;
    private boolean closed;
    private Listener listener;

    public ResidencyAppsViewModel(Context context, ResidencyAppCatalog.Source source) {
        this.source = Objects.requireNonNull(source, "source");
        this.catalog = new ResidencyAppCatalog(context);
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.executor = Executors.newSingleThreadExecutor(new NamedThreadFactory());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void load() {
        loadInternal(!hasLoaded);
    }

    private void loadInternal(boolean showSpinner) {
        if (closed) return;
        final int requestGeneration = ++generation;
        final boolean includeSystem = source == ResidencyAppCatalog.Source.MANAGED
                || showSystemApps;
        loading = true;
        if (showSpinner || !hasLoaded) {
            publish(new State(Status.LOADING, Collections.emptyList(), 0, false, false));
        } else {
            rebuild(true);
        }
        executor.execute(() -> {
            try {
                List<ResidencyAppItem> result = catalog.load(source, includeSystem);
                mainHandler.post(() -> {
                    if (closed || requestGeneration != generation) return;
                    loading = false;
                    hasLoaded = true;
                    loadedItems = result;
                    loadedIncludesSystemApps = includeSystem;
                    visibleLimit = Math.max(PAGE_SIZE, visibleLimit);
                    rebuild(false);
                });
            } catch (RuntimeException exception) {
                mainHandler.post(() -> {
                    if (closed || requestGeneration != generation) return;
                    loading = false;
                    if (!hasLoaded) {
                        publish(new State(Status.ERROR, Collections.emptyList(), 0, false, false));
                    } else {
                        rebuild(false);
                    }
                });
            }
        });
    }

    public void setQuery(String query) {
        String next = query == null ? "" : query;
        if (this.query.equals(next)) return;
        this.query = next;
        visibleLimit = PAGE_SIZE;
        rebuild(loading);
    }

    public void setModeFilter(ResidencyAppFilter.ModeFilter modeFilter) {
        Objects.requireNonNull(modeFilter, "modeFilter");
        if (this.modeFilter == modeFilter) return;
        this.modeFilter = modeFilter;
        visibleLimit = PAGE_SIZE;
        rebuild(loading);
    }

    public void setStatusFilter(ResidencyAppFilter.StatusFilter statusFilter) {
        Objects.requireNonNull(statusFilter, "statusFilter");
        if (this.statusFilter == statusFilter) return;
        this.statusFilter = statusFilter;
        visibleLimit = PAGE_SIZE;
        rebuild(loading);
    }

    public void setShowSystemApps(boolean showSystemApps) {
        if (this.showSystemApps == showSystemApps) return;
        this.showSystemApps = showSystemApps;
        visibleLimit = PAGE_SIZE;
        if (source == ResidencyAppCatalog.Source.PICKER
                && showSystemApps
                && hasLoaded
                && !loadedIncludesSystemApps) {
            loadInternal(false);
            return;
        }
        rebuild(loading);
    }

    public void loadNextPage() {
        if (closed || !hasLoaded) return;
        visibleLimit += PAGE_SIZE;
        rebuild(loading);
    }

    private void rebuild(boolean refreshing) {
        if (closed || !hasLoaded) return;
        if (loadedItems.isEmpty()) {
            publish(new State(Status.EMPTY, Collections.emptyList(), 0, false, refreshing));
            return;
        }
        List<ResidencyAppItem> filtered = ResidencyAppFilter.apply(
                loadedItems, source, query, modeFilter, statusFilter, showSystemApps);
        if (filtered.isEmpty()) {
            publish(new State(Status.EMPTY, Collections.emptyList(), 0, false, refreshing));
            return;
        }
        int count = Math.min(visibleLimit, filtered.size());
        publish(new State(
                Status.CONTENT,
                filtered.subList(0, count),
                filtered.size(),
                count < filtered.size(),
                refreshing));
    }

    private void publish(State state) {
        Listener current = listener;
        if (current != null) current.onStateChanged(state);
    }

    @Override
    public void close() {
        closed = true;
        generation++;
        listener = null;
        executor.shutdownNow();
    }

    private static final class NamedThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "ResidencyAppsLoader");
            thread.setDaemon(true);
            return thread;
        }
    }
}
