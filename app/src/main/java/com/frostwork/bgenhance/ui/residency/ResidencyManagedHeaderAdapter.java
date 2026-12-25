package com.frostwork.bgenhance.ui.residency;

import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import com.frostwork.bgenhance.R;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import java.util.List;
import java.util.Objects;

/** Scrollable heading and filters shown before managed residency rules. */
final class ResidencyManagedHeaderAdapter
        extends RecyclerView.Adapter<ResidencyManagedHeaderAdapter.HeaderViewHolder> {
    private static final Object PAYLOAD_RESULT_COUNT = new Object();
    private static final Object PAYLOAD_GLOBAL_BANNER = new Object();

    interface Listener {
        void onQueryChanged(String query);
        void onModeFilterChanged(int position);
        void onStatusFilterChanged(int position);
    }

    private final Listener listener;
    private String query;
    private int modeFilterIndex;
    private int statusFilterIndex;
    private boolean filtersVisible;
    @Nullable private String resultCount;
    @Nullable private String globalBanner;
    private boolean globalBannerWarning;

    ResidencyManagedHeaderAdapter(
            String query,
            int modeFilterIndex,
            int statusFilterIndex,
            Listener listener) {
        this.query = query == null ? "" : query;
        this.modeFilterIndex = modeFilterIndex;
        this.statusFilterIndex = statusFilterIndex;
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    @NonNull
    @Override
    public HeaderViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new HeaderViewHolder(LayoutInflater.from(parent.getContext()).inflate(
                R.layout.item_residency_apps_header, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull HeaderViewHolder holder, int position) {
        holder.bind();
    }

    @Override
    public void onBindViewHolder(
            @NonNull HeaderViewHolder holder,
            int position,
            @NonNull List<Object> payloads) {
        if (!payloads.isEmpty() && containsOnlyPartialPayloads(payloads)) {
            for (Object payload : payloads) {
                if (payload == PAYLOAD_RESULT_COUNT) {
                    holder.bindResultCount();
                } else if (payload == PAYLOAD_GLOBAL_BANNER) {
                    holder.bindGlobalBanner();
                }
            }
            return;
        }
        onBindViewHolder(holder, position);
    }

    @Override
    public int getItemCount() {
        return 1;
    }

    String query() {
        return query;
    }

    int modeFilterIndex() {
        return modeFilterIndex;
    }

    int statusFilterIndex() {
        return statusFilterIndex;
    }

    boolean hasActiveFilters() {
        return !query.isEmpty() || modeFilterIndex != 0 || statusFilterIndex != 0;
    }

    void setPresentation(boolean filtersVisible, @Nullable String resultCount) {
        boolean filtersChanged = this.filtersVisible != filtersVisible;
        boolean resultCountChanged = !Objects.equals(this.resultCount, resultCount);
        if (!filtersChanged && !resultCountChanged) return;

        this.filtersVisible = filtersVisible;
        this.resultCount = resultCount;
        if (filtersChanged) {
            notifyItemChanged(0);
        } else {
            notifyItemChanged(0, PAYLOAD_RESULT_COUNT);
        }
    }

    void setGlobalBanner(@Nullable String text, boolean warning) {
        if (Objects.equals(this.globalBanner, text) && this.globalBannerWarning == warning) {
            return;
        }
        this.globalBanner = text;
        this.globalBannerWarning = warning;
        notifyItemChanged(0, PAYLOAD_GLOBAL_BANNER);
    }

    private static boolean containsOnlyPartialPayloads(List<Object> payloads) {
        for (Object payload : payloads) {
            if (payload != PAYLOAD_RESULT_COUNT && payload != PAYLOAD_GLOBAL_BANNER) {
                return false;
            }
        }
        return true;
    }

    void resetFilters() {
        if (!hasActiveFilters()) return;
        query = "";
        modeFilterIndex = 0;
        statusFilterIndex = 0;
        notifyItemChanged(0);
        listener.onQueryChanged("");
        listener.onModeFilterChanged(0);
        listener.onStatusFilterChanged(0);
    }

    final class HeaderViewHolder extends RecyclerView.ViewHolder {
        private final View filters;
        private final TextInputEditText search;
        private final MaterialAutoCompleteTextView modeFilter;
        private final MaterialAutoCompleteTextView statusFilter;
        private final TextView count;
        @Nullable private final TextView banner;
        private final String[] modes;
        private final String[] statuses;
        private boolean binding;

        HeaderViewHolder(View itemView) {
            super(itemView);
            filters = itemView.findViewById(R.id.residency_filters);
            search = itemView.findViewById(R.id.residency_search);
            modeFilter = itemView.findViewById(R.id.residency_mode_filter);
            statusFilter = itemView.findViewById(R.id.residency_status_filter);
            count = itemView.findViewById(R.id.residency_result_count);
            banner = itemView.findViewById(R.id.residency_global_banner);
            modes = itemView.getResources().getStringArray(R.array.residency_mode_filters);
            statuses = itemView.getResources().getStringArray(R.array.residency_status_filters);
            ResidencyDropdowns.setItems(modeFilter, modes);
            ResidencyDropdowns.setItems(statusFilter, statuses);
            float fontScale = itemView.getResources().getConfiguration().fontScale;
            ResidencyFilterRows.stackForLargeText(
                    itemView,
                    fontScale,
                    R.id.residency_mode_filter_row,
                    R.id.residency_mode_filter_label,
                    R.id.residency_mode_filter);
            ResidencyFilterRows.stackForLargeText(
                    itemView,
                    fontScale,
                    R.id.residency_status_filter_row,
                    R.id.residency_status_filter_label,
                    R.id.residency_status_filter);

            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(
                        CharSequence text, int start, int count, int after) {}

                @Override public void onTextChanged(
                        CharSequence text, int start, int before, int count) {
                    if (binding) return;
                    query = text == null ? "" : text.toString();
                    listener.onQueryChanged(query);
                }

                @Override public void afterTextChanged(Editable editable) {}
            });
            modeFilter.setOnItemClickListener((parent, view, position, id) -> {
                if (binding) return;
                modeFilterIndex = position;
                listener.onModeFilterChanged(position);
            });
            statusFilter.setOnItemClickListener((parent, view, position, id) -> {
                if (binding) return;
                statusFilterIndex = position;
                listener.onStatusFilterChanged(position);
            });
        }

        void bind() {
            binding = true;
            String current = search.getText() == null ? "" : search.getText().toString();
            if (!Objects.equals(current, query)) {
                search.setText(query);
                search.setSelection(search.length());
            }
            modeFilter.setText(modes[modeFilterIndex], false);
            statusFilter.setText(statuses[statusFilterIndex], false);
            filters.setVisibility(filtersVisible ? View.VISIBLE : View.GONE);
            bindGlobalBanner();
            bindResultCount();
            binding = false;
        }

        void bindResultCount() {
            count.setText(resultCount == null ? "" : resultCount);
            count.setVisibility(resultCount == null ? View.GONE : View.VISIBLE);
        }

        void bindGlobalBanner() {
            if (banner == null) return;
            if (globalBanner == null || globalBanner.isEmpty()) {
                banner.setVisibility(View.GONE);
                return;
            }
            banner.setVisibility(View.VISIBLE);
            banner.setText(globalBanner);
            banner.setBackgroundResource(globalBannerWarning
                    ? R.drawable.bg_notice_warning : R.drawable.bg_notice_info);
            banner.setTextColor(banner.getContext().getColor(globalBannerWarning
                    ? R.color.banner_warning_text : R.color.status_info_text));
        }
    }
}
