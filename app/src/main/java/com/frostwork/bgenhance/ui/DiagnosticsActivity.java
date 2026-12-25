package com.frostwork.bgenhance.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.PopupWindowCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.ModuleApplication;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.diagnostics.AtomicSafDiagnosticsExporter;
import com.frostwork.bgenhance.diagnostics.DiagnosticsExportCodec;
import com.frostwork.bgenhance.diagnostics.DiagnosticsQuery;
import com.frostwork.bgenhance.diagnostics.DiagnosticsReportMetadata;
import com.frostwork.bgenhance.diagnostics.ResidencyDiagnosticsBackend;
import com.frostwork.bgenhance.ui.diagnostics.DiagnosticsUiMapper;
import com.frostwork.bgenhance.ui.diagnostics.DiagnosticsViewModel;
import com.frostwork.bgenhance.ui.diagnostics.FullDiagnosticsExportViewModel;
import com.frostwork.bgenhance.ui.residency.ResidencyPolicyActivity;
import com.google.android.material.appbar.AppBarLayout;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;

/** Material diagnostics screen backed exclusively by the bounded SQLite store. */
public final class DiagnosticsActivity extends AppCompatActivity {
    private static final String STATE_SELECTED_TAB = "selected_tab";
    private static final String STATE_SEARCH_QUERY = "search_query";
    private static final long REFRESH_SETTLE_DELAY_MS = 1_200L;
    private static final long SEARCH_DEBOUNCE_MS = 150L;
    private final ActivityResultLauncher<String> fullExportDocumentLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.CreateDocument(
                            AtomicSafDiagnosticsExporter.MIME_TYPE),
                    this::onFullExportDocumentSelected);

    private ResidencyDiagnosticsBackend backend;
    private DiagnosticsViewModel viewModel;
    private FullDiagnosticsExportViewModel fullExportViewModel;
    private DiagnosticsRowsAdapter adapter;
    private AppBarLayout appBar;
    private MaterialToolbar toolbar;
    private RecyclerView list;
    private MaterialButtonToggleGroup tabs;
    private View searchLayout;
    private TextInputEditText searchInput;
    private LinearProgressIndicator progressBar;
    private TextView resultCount;
    private TextView historyNotice;
    private View loadingState;
    private TextView loadingText;
    private View emptyState;
    private TextView emptyTitle;
    private TextView emptySummary;
    private View errorState;
    private DiagnosticsViewModel.State currentState;
    private PopupWindow optionsPopup;
    private AlertDialog activeDialog;
    private Toast activeToast;
    private boolean clearInFlight;
    private boolean exportInFlight;
    private boolean started;
    private boolean destroyed;
    private boolean resumedOnce;
    private String pendingQuery = "";

    private final ModuleApplication.StateListener moduleStateListener = () ->
            runOnUiThread(() -> {
                if (!destroyed && viewModel != null && !clearInFlight) {
                    viewModel.refreshSilently();
                }
            });
    private final Runnable settledRefresh = () -> {
        if (!destroyed && viewModel != null && !clearInFlight) {
            viewModel.refreshSilently();
        }
    };
    private final Runnable applySearchRunnable = () -> {
        if (!destroyed && viewModel != null) {
            viewModel.setApplicationQuery(pendingQuery);
        }
    };
    private final FullDiagnosticsExportViewModel.Listener fullExportListener =
            this::renderFullExport;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostics);
        UiUtils.applyWindowStyle(this);
        backend = ModuleApplication.initializeDiagnostics(this);
        fullExportViewModel = FullDiagnosticsExportViewModel.create(this, this, backend);
        bindViews();
        UiUtils.applyEdgeToEdge(this, appBar, list, null);
        bindToolbar();
        int initialTab = savedInstanceState == null
                ? 0 : savedInstanceState.getInt(STATE_SELECTED_TAB, 0);
        String initialQuery = savedInstanceState == null
                ? "" : savedInstanceState.getString(STATE_SEARCH_QUERY, "");
        bindTabs(initialTab);
        bindSearch(initialQuery);

        viewModel = DiagnosticsViewModel.create(this, backend, this::runOnUiThread);
        viewModel.setListener(this::render);
        if (!initialQuery.isEmpty()) {
            viewModel.setApplicationQuery(initialQuery);
        }
        bindListPaging();
        viewModel.load(viewForTab(selectedTabIndex()));
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        fullExportViewModel.setListener(fullExportListener);
        ModuleApplication.addStateListener(moduleStateListener);
        updateBusyProgress();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (resumedOnce) {
            if (viewModel != null && !clearInFlight) viewModel.refreshSilently();
        } else {
            resumedOnce = true;
        }
    }

    @Override
    protected void onStop() {
        started = false;
        ModuleApplication.removeStateListener(moduleStateListener);
        fullExportViewModel.removeListener(fullExportListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        list.removeCallbacks(settledRefresh);
        if (searchInput != null) searchInput.removeCallbacks(applySearchRunnable);
        if (fullExportViewModel != null) {
            fullExportViewModel.removeListener(fullExportListener);
        }
        if (viewModel != null) viewModel.close();
        if (adapter != null) adapter.close();
        if (optionsPopup != null) optionsPopup.dismiss();
        dismissActiveDialog();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt(STATE_SELECTED_TAB, selectedTabIndex());
        outState.putString(STATE_SEARCH_QUERY, pendingQuery);
        super.onSaveInstanceState(outState);
    }

    private void bindViews() {
        appBar = findViewById(R.id.diagnostics_app_bar);
        toolbar = findViewById(R.id.toolbar);
        list = findViewById(R.id.diagnostics_list);
        tabs = findViewById(R.id.diagnostics_tabs);
        searchLayout = findViewById(R.id.diagnostics_search_layout);
        searchInput = findViewById(R.id.diagnostics_search_input);
        progressBar = findViewById(R.id.diagnostics_progress_bar);
        resultCount = findViewById(R.id.diagnostics_result_count);
        historyNotice = findViewById(R.id.diagnostics_history_notice);
        loadingState = findViewById(R.id.diagnostics_loading_state);
        loadingText = findViewById(R.id.diagnostics_loading_text);
        emptyState = findViewById(R.id.diagnostics_empty_state);
        emptyTitle = findViewById(R.id.diagnostics_empty_title);
        emptySummary = findViewById(R.id.diagnostics_empty_summary);
        errorState = findViewById(R.id.diagnostics_error_state);
        adapter = new DiagnosticsRowsAdapter(
                this,
                (packageName, userId) -> startActivity(
                        createPolicyIntent(this, packageName, userId)),
                behavior -> startActivity(
                        DiagnosticsBehaviorDetailActivity.createIntent(this, behavior)),
                this::showHookDetailDialog);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);
        findViewById(R.id.diagnostics_retry).setOnClickListener(view -> viewModel.refresh());
    }

    private void showHookDetailDialog(
            DiagnosticsUiMapper.HookTargetRow row, CharSequence title) {
        String configRev = row.configRevision >= 0 ? String.valueOf(row.configRevision) : "-";
        String policyRev = row.policyRevision >= 0 ? String.valueOf(row.policyRevision) : "-";
        String errorText = row.lastError.isEmpty()
                ? getString(R.string.diagnostics_hook_error_none) : row.lastError;
        String installText = row.installStatus.isEmpty()
                ? row.status.name() : row.installStatus;
        String details = getString(
                R.string.diagnostics_hook_detail_body,
                row.hookTargetId,
                row.expectedProcessId,
                installText,
                row.rawHitCount,
                row.parsedCount,
                row.identityResolvedCount,
                configRev,
                policyRev,
                errorText);
        showTrackedDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(details)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.diagnostics_hook_detail_copy, (d, which) -> {
                    ClipboardManager clipboard = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        try {
                            clipboard.setPrimaryClip(ClipData.newPlainText(title, details));
                            showToast(R.string.diagnostics_hook_detail_copied, Toast.LENGTH_SHORT);
                        } catch (RuntimeException ignored) {
                            showToast(R.string.diagnostics_export_failed, Toast.LENGTH_SHORT);
                        }
                    }
                })
                .create());
    }

    static Intent createPolicyIntent(Context context, String packageName, int userId) {
        if (userId < 0) throw new IllegalArgumentException("userId must be known");
        return new Intent(context, ResidencyPolicyActivity.class)
                .putExtra(ResidencyPolicyActivity.EXTRA_PACKAGE_NAME, packageName)
                .putExtra(ResidencyPolicyActivity.EXTRA_USER_ID, userId);
    }

    private void bindToolbar() {
        toolbar.setNavigationOnClickListener(view -> finish());
        toolbar.inflateMenu(R.menu.menu_diagnostics);
        toolbar.setOnMenuItemClickListener(item -> {
            if (clearInFlight) return true;
            if (item.getItemId() == R.id.action_refresh_diagnostics) {
                refreshDiagnostics();
                return true;
            }
            if (item.getItemId() == R.id.action_export_diagnostics) {
                exportDiagnostics();
                return true;
            }
            if (item.getItemId() == R.id.action_save_full_diagnostics) {
                confirmFullExport();
                return true;
            }
            if (item.getItemId() == R.id.action_clear_diagnostics) {
                confirmClear();
                return true;
            }
            if (item.getItemId() == R.id.action_more_diagnostics) {
                View anchor = toolbar.findViewById(R.id.action_more_diagnostics);
                showOptionsPopup(anchor == null ? toolbar : anchor);
                return true;
            }
            return false;
        });
    }

    private void bindTabs(int selectedIndex) {
        int index = Math.max(0, Math.min(2, selectedIndex));
        tabs.check(buttonIdForTab(index));
        updateSearchVisibility(index);
        tabs.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (isChecked && viewModel != null && !clearInFlight) {
                int tabIndex = tabIndexForButton(checkedId);
                updateSearchVisibility(tabIndex);
                hideKeyboard();
                list.scrollToPosition(0);
                viewModel.load(viewForTab(tabIndex));
            }
        });
    }

    private void bindSearch(String initialQuery) {
        pendingQuery = initialQuery == null ? "" : initialQuery;
        if (searchInput == null) return;
        if (!pendingQuery.isEmpty()) searchInput.setText(pendingQuery);
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override
            public void afterTextChanged(Editable s) {
                pendingQuery = s == null ? "" : s.toString().trim();
                searchInput.removeCallbacks(applySearchRunnable);
                searchInput.postDelayed(applySearchRunnable, SEARCH_DEBOUNCE_MS);
            }
        });
    }

    private void updateSearchVisibility(int tabIndex) {
        if (searchLayout != null) {
            searchLayout.setVisibility(tabIndex == 0 ? View.VISIBLE : View.GONE);
        }
    }

    private void hideKeyboard() {
        if (searchInput == null) return;
        InputMethodManager imm = (InputMethodManager)
                getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        }
        searchInput.clearFocus();
    }

    private int selectedTabIndex() {
        return tabIndexForButton(tabs.getCheckedButtonId());
    }

    private static int buttonIdForTab(int position) {
        if (position == 1) return R.id.diagnostics_tab_behaviors;
        if (position == 2) return R.id.diagnostics_tab_hooks;
        return R.id.diagnostics_tab_applications;
    }

    private static int tabIndexForButton(int buttonId) {
        if (buttonId == R.id.diagnostics_tab_behaviors) return 1;
        if (buttonId == R.id.diagnostics_tab_hooks) return 2;
        return 0;
    }

    private void showOptionsPopup(View anchor) {
        if (clearInFlight) return;
        if (optionsPopup != null) optionsPopup.dismiss();
        FrameLayout popupParent = new FrameLayout(this);
        View content = LayoutInflater.from(this).inflate(
                R.layout.popup_diagnostics_options, popupParent, false);
        MaterialCheckBox verbose = content.findViewById(
                R.id.diagnostics_popup_verbose_switch);
        verbose.setContentDescription(getString(
                R.string.setting_switch_accessibility_summary,
                getString(R.string.verbose_title),
                getString(R.string.verbose_summary)));
        verbose.setChecked(ModuleSettings.getLocalBoolean(
                this, ModuleSettings.KEY_VERBOSE_LOG));
        boolean[] bindingVerbose = { false };
        verbose.setOnCheckedChangeListener((button, checked) -> {
            if (bindingVerbose[0]) return;
            if (checked) {
                bindingVerbose[0] = true;
                button.setChecked(false);
                bindingVerbose[0] = false;
                dismissOptionsPopup();
                confirmVerboseLogging();
                return;
            }
            if (!saveVerboseLogging(false)) {
                bindingVerbose[0] = true;
                button.setChecked(true);
                bindingVerbose[0] = false;
            }
        });
        content.findViewById(R.id.diagnostics_popup_verbose_row).setOnClickListener(
                view -> verbose.toggle());
        View saveItem = content.findViewById(R.id.diagnostics_popup_save);
        boolean exportBusy = exportInFlight || isFullExportBusy();
        saveItem.setEnabled(!exportBusy);
        saveItem.setAlpha(exportBusy ? 0.5f : 1f);
        saveItem.setOnClickListener(view -> {
            dismissOptionsPopup();
            confirmFullExport();
        });
        View clearItem = content.findViewById(R.id.diagnostics_popup_clear);
        clearItem.setEnabled(!exportBusy);
        clearItem.setAlpha(exportBusy ? 0.5f : 1f);
        clearItem.setOnClickListener(view -> {
            dismissOptionsPopup();
            confirmClear();
        });

        int width = Math.min(dp(224), getResources().getDisplayMetrics().widthPixels
                - dp(32));
        width = Math.max(1, width);
        content.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        Rect visibleFrame = new Rect();
        anchor.getWindowVisibleDisplayFrame(visibleFrame);
        int[] anchorLocation = new int[2];
        anchor.getLocationOnScreen(anchorLocation);
        int availableBelow = visibleFrame.bottom
                - (anchorLocation[1] + anchor.getHeight());
        int availableAbove = anchorLocation[1] - visibleFrame.top;
        int availableHeight = Math.max(availableBelow, availableAbove);
        if (availableHeight <= 0) availableHeight = visibleFrame.height();
        if (availableHeight <= 0) {
            availableHeight = getResources().getDisplayMetrics().heightPixels;
        }
        int height = constrainedPopupHeight(
                content.getMeasuredHeight(), availableHeight, dp(12));
        PopupWindow popup = new PopupWindow(
                content, width, height, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));
        popup.setClippingEnabled(true);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        popup.setOnDismissListener(() -> {
            if (optionsPopup == popup) optionsPopup = null;
        });
        optionsPopup = popup;
        PopupWindowCompat.showAsDropDown(popup, anchor, 0, dp(4), Gravity.END);
    }

    private void dismissOptionsPopup() {
        if (optionsPopup != null) optionsPopup.dismiss();
    }

    private void confirmVerboseLogging() {
        showTrackedDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.verbose_confirm_title)
                .setMessage(R.string.verbose_confirm_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.verbose_confirm_enable,
                        (dialog, which) -> saveVerboseLogging(true))
                .create());
    }

    private boolean saveVerboseLogging(boolean enabled) {
        boolean saved = ModuleSettings.setBoolean(
                this, ModuleSettings.KEY_VERBOSE_LOG, enabled);
        showToast(saved ? R.string.settings_saved : R.string.settings_save_failed,
                saved ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG);
        return saved;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    static int constrainedPopupHeight(
            int desiredHeight, int visibleHeight, int verticalMargin) {
        int maximumHeight = Math.max(1, visibleHeight - Math.max(0, verticalMargin));
        return Math.max(1, Math.min(Math.max(1, desiredHeight), maximumHeight));
    }

    private void bindListPaging() {
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    hideKeyboard();
                }
            }

            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                if (dy > 0 && currentState != null && currentState.hasMore
                        && !recyclerView.canScrollVertically(1)) {
                    viewModel.loadNextPage();
                }
            }
        });
    }

    private void render(DiagnosticsViewModel.State state) {
        if (destroyed || clearInFlight) return;
        currentState = state;
        boolean loading = state.status == DiagnosticsViewModel.Status.IDLE
                || state.status == DiagnosticsViewModel.Status.LOADING;
        boolean content = state.status == DiagnosticsViewModel.Status.CONTENT;
        boolean empty = state.status == DiagnosticsViewModel.Status.EMPTY;
        boolean error = state.status == DiagnosticsViewModel.Status.ERROR;
        if (!content && appBar != null) {
            appBar.setExpanded(true, false);
        }
        loadingText.setText(R.string.diagnostics_loading);
        loadingState.setVisibility(loading ? View.VISIBLE : View.GONE);
        list.setVisibility(content ? View.VISIBLE : View.GONE);
        emptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        errorState.setVisibility(error ? View.VISIBLE : View.GONE);
        resultCount.setVisibility(content || empty ? View.VISIBLE : View.INVISIBLE);
        boolean aggregateView = state.view == DiagnosticsViewModel.View.APPLICATION
                || state.view == DiagnosticsViewModel.View.BEHAVIOR;
        historyNotice.setVisibility(
                (content || empty) && aggregateView && state.historyTruncated
                        ? View.VISIBLE : View.GONE);
        updateBusyProgress();

        if (content) {
            adapter.submitList(state.items);
            resultCount.setText(resultCountText(state.view, state.totalItemCount));
        } else if (empty) {
            adapter.submitList(java.util.Collections.emptyList());
            resultCount.setText(resultCountText(state.view, 0));
            renderEmpty(state.view);
        } else if (!loading) {
            adapter.submitList(java.util.Collections.emptyList());
        }
    }

    private void updateBusyProgress() {
        if (progressBar == null) return;
        boolean busy = (currentState != null && currentState.refreshing)
                || exportInFlight
                || isFullExportBusy();
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void setControlsInteractive(boolean enabled) {
        if (tabs != null) {
            tabs.setEnabled(enabled);
            for (int i = 0; i < tabs.getChildCount(); i++) {
                tabs.getChildAt(i).setEnabled(enabled);
            }
        }
        if (searchInput != null) searchInput.setEnabled(enabled);
        if (toolbar != null && toolbar.getMenu() != null) {
            for (int i = 0; i < toolbar.getMenu().size(); i++) {
                toolbar.getMenu().getItem(i).setEnabled(enabled);
            }
        }
    }

    private void renderEmpty(DiagnosticsViewModel.View view) {
        if (view == DiagnosticsViewModel.View.APPLICATION && !pendingQuery.isEmpty()) {
            emptyTitle.setText(R.string.diagnostics_search_empty_title);
            emptySummary.setText(R.string.diagnostics_search_empty_summary);
        } else if (view == DiagnosticsViewModel.View.APPLICATION) {
            emptyTitle.setText(R.string.diagnostics_apps_empty_title);
            emptySummary.setText(R.string.diagnostics_apps_empty_summary);
        } else {
            emptyTitle.setText(R.string.diagnostics_empty_title);
            emptySummary.setText(R.string.diagnostics_empty_summary);
        }
    }

    private String resultCountText(DiagnosticsViewModel.View view, int count) {
        if (view == DiagnosticsViewModel.View.APPLICATION) {
            return getString(R.string.diagnostics_application_count, count);
        }
        if (view == DiagnosticsViewModel.View.BEHAVIOR) {
            return getString(R.string.diagnostics_behavior_count, count);
        }
        return getString(R.string.diagnostics_hook_count, count);
    }

    private void refreshDiagnostics() {
        if (clearInFlight) return;
        ModuleSettings.notifyConfigChanged(this);
        viewModel.refreshSilently();
        showToast(R.string.diagnostics_refresh_sent, Toast.LENGTH_SHORT);
        list.removeCallbacks(settledRefresh);
        list.postDelayed(settledRefresh, REFRESH_SETTLE_DELAY_MS);
    }

    private void exportDiagnostics() {
        if (clearInFlight || exportInFlight || isFullExportBusy()) return;
        exportInFlight = true;
        updateBusyProgress();
        DiagnosticsReportMetadata metadata =
                DiagnosticsReportMetadata.capture(this, false);
        showToast(R.string.diagnostics_export_preparing, Toast.LENGTH_SHORT);
        backend.exportAsync(
                        DiagnosticsQuery.ExportOptions.redactedDefaults(),
                        FeatureIds.all())
                .thenApply(snapshot -> {
                    if (snapshot == null || !snapshot.errorCode.isEmpty()) return null;
                    return DiagnosticsExportCodec.encode(snapshot, metadata);
                })
                .whenComplete((encoded, error) -> runOnUiThread(() -> {
                    exportInFlight = false;
                    updateBusyProgress();
                    if (destroyed) return;
                    if (error != null || encoded == null || !encoded.successful()) {
                        showToast(R.string.diagnostics_export_failed, Toast.LENGTH_LONG);
                        return;
                    }
                    ClipboardManager clipboard = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard == null) {
                        showToast(R.string.diagnostics_export_failed, Toast.LENGTH_LONG);
                        return;
                    }
                    try {
                        clipboard.setPrimaryClip(ClipData.newPlainText(
                                getString(R.string.app_name), encoded.json));
                        showToast(R.string.diagnostics_export_copied, Toast.LENGTH_LONG);
                    } catch (RuntimeException copyError) {
                        showToast(R.string.diagnostics_export_failed, Toast.LENGTH_LONG);
                    }
                }));
    }

    private void confirmFullExport() {
        if (clearInFlight || exportInFlight || fullExportViewModel == null
                || fullExportViewModel.state().status
                != FullDiagnosticsExportViewModel.Status.IDLE) return;
        showTrackedDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.diagnostics_full_export_confirm_title)
                .setMessage(R.string.diagnostics_full_export_confirm_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(
                        R.string.diagnostics_full_export_choose_location,
                        (dialog, which) -> prepareFullExport())
                .create());
    }

    private void prepareFullExport() {
        DiagnosticsReportMetadata metadata = DiagnosticsReportMetadata.capture(this, true);
        if (!fullExportViewModel.prepare(metadata)) return;
        updateBusyProgress();
        showToast(R.string.diagnostics_full_export_preparing, Toast.LENGTH_SHORT);
    }

    private void onFullExportDocumentSelected(Uri documentUri) {
        if (fullExportViewModel != null) {
            fullExportViewModel.onDestinationSelected(documentUri);
            updateBusyProgress();
        }
    }

    private void renderFullExport(FullDiagnosticsExportViewModel.State state) {
        updateBusyProgress();
        if (destroyed || !started || state == null) return;
        if (state.status == FullDiagnosticsExportViewModel.Status.READY) {
            FullDiagnosticsExportViewModel.DestinationRequest request =
                    fullExportViewModel.takeDestinationRequest();
            if (request == null) return;
            try {
                fullExportDocumentLauncher.launch(request.displayName);
            } catch (Throwable ignored) {
                fullExportViewModel.destinationLaunchFailed(request.operationId);
            }
            return;
        }
        if (state.status != FullDiagnosticsExportViewModel.Status.SUCCESS
                && state.status != FullDiagnosticsExportViewModel.Status.ERROR) return;

        FullDiagnosticsExportViewModel.Completion completion =
                fullExportViewModel.consumeCompletion(state.operationId);
        if (completion == null) return;
        if (completion.successful) {
            showToast(R.string.diagnostics_full_export_saved, Toast.LENGTH_LONG);
        } else if (FullDiagnosticsExportViewModel.ERROR_INCOMPLETE_REPORT.equals(
                completion.errorCode)) {
            showToast(R.string.diagnostics_full_export_incomplete, Toast.LENGTH_LONG);
        } else if (FullDiagnosticsExportViewModel.ERROR_HISTORY_TRUNCATED.equals(
                completion.errorCode)) {
            showToast(R.string.diagnostics_full_export_history_truncated, Toast.LENGTH_LONG);
        } else if (completion.destinationCreated
                && !completion.incompleteDocumentDeleted) {
            showToast(R.string.diagnostics_full_export_partial_remains, Toast.LENGTH_LONG);
        } else if ("destination_name_changed".equals(completion.errorCode)) {
            showToast(R.string.diagnostics_full_export_name_changed, Toast.LENGTH_LONG);
        } else if (completion.destinationCreated) {
            showToast(R.string.diagnostics_full_export_failed_cleaned, Toast.LENGTH_LONG);
        } else {
            showToast(R.string.diagnostics_full_export_failed, Toast.LENGTH_LONG);
        }
    }

    private boolean isFullExportBusy() {
        return fullExportViewModel != null && fullExportViewModel.state().busy();
    }

    private void confirmClear() {
        if (clearInFlight || isFullExportBusy()) return;
        showTrackedDialog(new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.reset_stats_title)
                .setMessage(R.string.reset_stats_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.reset, (dialog, which) -> clearDiagnostics())
                .create());
    }

    private void showTrackedDialog(AlertDialog dialog) {
        dismissActiveDialog();
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        activeDialog = dialog;
        dialog.show();
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            if (activeDialog.isShowing()) activeDialog.dismiss();
            activeDialog = null;
        }
    }

    private void showToast(int messageRes, int duration) {
        if (activeToast != null) activeToast.cancel();
        activeToast = Toast.makeText(this, messageRes, duration);
        activeToast.show();
    }

    private void clearDiagnostics() {
        clearInFlight = true;
        setControlsInteractive(false);
        dismissOptionsPopup();
        currentState = null;
        adapter.submitList(java.util.Collections.emptyList());
        list.setVisibility(View.GONE);
        emptyState.setVisibility(View.GONE);
        errorState.setVisibility(View.GONE);
        resultCount.setVisibility(View.INVISIBLE);
        if (appBar != null) appBar.setExpanded(true, false);
        loadingText.setText(R.string.diagnostics_clearing);
        loadingState.setVisibility(View.VISIBLE);

        backend.clearAsync(DiagnosticsQuery.ClearScope.USER_ACTIVITY)
                .whenComplete((result, error) -> runOnUiThread(() -> {
                    if (destroyed) return;
                    clearInFlight = false;
                    setControlsInteractive(true);
                    if (error == null && result != null && result.success
                            && result.epoch >= 0L) {
                        ModuleApplication.publishDiagnosticsEpoch(result.epoch);
                        showToast(R.string.stats_reset_done, Toast.LENGTH_SHORT);
                    } else {
                        showToast(R.string.diagnostics_clear_failed, Toast.LENGTH_LONG);
                    }
                    viewModel.load(viewForTab(selectedTabIndex()));
                }));
    }

    private static DiagnosticsViewModel.View viewForTab(int position) {
        if (position == 1) return DiagnosticsViewModel.View.BEHAVIOR;
        if (position == 2) return DiagnosticsViewModel.View.HOOK_TARGET;
        return DiagnosticsViewModel.View.APPLICATION;
    }
}
