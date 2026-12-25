package com.frostwork.bgenhance.ui.residency;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.BridgeContract;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.diagnostics.DiagnosticsHookState;
import com.frostwork.bgenhance.diagnostics.DiagnosticsQuery;
import com.frostwork.bgenhance.ui.HookStatusViewModel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;

public final class ResidencyUnsupportedControlTest {
    @Test
    public void unsupportedActiveProtectionCanBeTurnedOffButNotEnabledAgain() {
        assertTrue(ResidencyPolicyDetailActivity.isUnsupportedSwitchEditable(
                true, true, true));
        assertFalse(ResidencyPolicyDetailActivity.isUnsupportedSwitchEditable(
                true, true, false));
    }

    @Test
    public void parentRestrictionStillWinsAndSupportedControlRemainsEditable() {
        assertFalse(ResidencyPolicyDetailActivity.isUnsupportedSwitchEditable(
                false, false, true));
        assertTrue(ResidencyPolicyDetailActivity.isUnsupportedSwitchEditable(
                true, false, false));
    }

    @Test
    public void normalFreezeRemainsAvailableWhenEitherHansOrAndroidFreezeWorks() {
        HookStatusViewModel.State onlyAndroidWorks = readyState(Arrays.asList(
                row(HookTargetIds.HANS_FREEZE_DISPATCH, "UNSUPPORTED_TARGET"),
                row(HookTargetIds.ANDROID_FREEZE, "INSTALLED")));
        assertFalse(ResidencyPolicyDetailActivity.isNormalFreezeUnavailable(onlyAndroidWorks));

        HookStatusViewModel.State onlyHansWorks = readyState(Arrays.asList(
                row(HookTargetIds.HANS_FREEZE_DISPATCH, "INSTALLED"),
                row(HookTargetIds.ANDROID_FREEZE, "UNSUPPORTED_TARGET")));
        assertFalse(ResidencyPolicyDetailActivity.isNormalFreezeUnavailable(onlyHansWorks));

        HookStatusViewModel.State bothUnavailable = readyState(Arrays.asList(
                row(HookTargetIds.HANS_FREEZE_DISPATCH, "UNSUPPORTED_TARGET"),
                row(HookTargetIds.ANDROID_FREEZE, "UNSUPPORTED_TARGET")));
        assertTrue(ResidencyPolicyDetailActivity.isNormalFreezeUnavailable(bothUnavailable));
    }

    private static DiagnosticsHookState row(String targetId, String status) {
        return DiagnosticsHookState.builder()
                .processId(BridgeContract.PROCESS_SYSTEM_SERVER)
                .hookTargetId(targetId)
                .installStatus(status)
                .bootId("boot-1")
                .build();
    }

    private static HookStatusViewModel.State readyState(List<DiagnosticsHookState> rows) {
        List<HookStatusViewModel.State> states = new ArrayList<>();
        HookStatusViewModel vm = new HookStatusViewModel(
                new HookStatusViewModel.Source() {
                    @Override
                    public String currentBootId() {
                        return "boot-1";
                    }

                    @Override
                    public CompletableFuture<DiagnosticsQuery.HookStatePage> queryHookStatesAsync(
                            int limit) {
                        return CompletableFuture.completedFuture(
                                new DiagnosticsQuery.HookStatePage(rows, ""));
                    }
                },
                Runnable::run);
        vm.setListener(states::add);
        vm.refresh();
        vm.close();
        return states.get(states.size() - 1);
    }
}
