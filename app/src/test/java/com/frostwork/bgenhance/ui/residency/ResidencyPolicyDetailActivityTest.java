package com.frostwork.bgenhance.ui.residency;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.view.View;
import android.widget.RadioGroup;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.residency.model.FreezePolicy;
import com.frostwork.bgenhance.residency.model.ResidencyMode;
import com.frostwork.bgenhance.residency.model.ResidencyPresets;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public final class ResidencyPolicyDetailActivityTest {
    private static final String PACKAGE_NAME = "com.example.detail";

    @Test
    public void eachRequestShowsOnlyItsTargetPolicyCard() {
        int[] cards = {
            R.id.residency_detail_kill,
            R.id.residency_detail_freeze,
            R.id.residency_detail_wake,
            R.id.residency_detail_resource,
            R.id.residency_detail_refreeze
        };
        ResidencyPolicyEditorContract.Section[] sections =
                ResidencyPolicyEditorContract.Section.values();

        for (int target = 0; target < sections.length; target++) {
            ActivityController<ResidencyPolicyDetailActivity> controller =
                    controller(sections[target]);
            ResidencyPolicyDetailActivity activity = controller.get();
            for (int index = 0; index < cards.length; index++) {
                assertEquals(index == target ? View.VISIBLE : View.GONE,
                        activity.findViewById(cards[index]).getVisibility());
            }
            controller.pause().stop().destroy();
        }
    }

    @Test
    public void selectingAfterWakeFillsSafeDefaultsInsteadOfBlankFields() {
        ActivityController<ResidencyPolicyDetailActivity> controller =
                controller(ResidencyPolicyEditorContract.Section.REFREEZE);
        ResidencyPolicyDetailActivity activity = controller.get();

        ((RadioGroup) activity.findViewById(R.id.residency_refreeze_group))
                .check(R.id.residency_refreeze_after_wake);

        assertText(activity, R.id.residency_refreeze_default_value, "60");
        assertText(activity, R.id.residency_refreeze_packet_value, "60");
        assertText(activity, R.id.residency_refreeze_alarm_value, "120");
        assertText(activity, R.id.residency_refreeze_binder_value, "60");
        assertText(activity, R.id.residency_refreeze_service_value, "60");
        assertText(activity, R.id.residency_refreeze_broadcast_value, "60");
        assertText(activity, R.id.residency_refreeze_job_value, "60");
        controller.pause().stop().destroy();
    }

    @Test
    public void fullFreezeExemptionDisablesOverriddenControlsAndReturnsNormalizedPolicy() {
        ActivityController<ResidencyPolicyDetailActivity> controller =
                controller(ResidencyPolicyEditorContract.Section.FREEZE);
        ResidencyPolicyDetailActivity activity = controller.get();
        MaterialSwitch full = activity.findViewById(R.id.residency_freeze_full_exemption);

        full.setChecked(true);
        assertFalse(activity.findViewById(R.id.residency_freeze_normal).isEnabled());
        assertFalse(activity.findViewById(R.id.residency_freeze_custom_timing).isEnabled());
        activity.findViewById(R.id.residency_detail_done).performClick();

        ShadowActivity shadow = Shadow.extract(activity);
        assertEquals(Activity.RESULT_OK, shadow.getResultCode());
        ResidencyPolicyDraft result = ResidencyPolicyEditorContract.readResult(
                shadow.getResultIntent(),
                PACKAGE_NAME,
                ResidencyPolicyEditorContract.Section.FREEZE);
        FreezePolicy freeze = result.customFreezePolicy();
        assertTrue(freeze.fullExemption());
        assertFalse(freeze.allowNormalFreeze());
        assertFalse(freeze.customTiming());
        assertEquals(0L, freeze.rToMDelayMs());
        assertEquals(0L, freeze.mToFDelayMs());
        controller.destroy();
    }

    @Test
    public void retiredCoreExemptionIsClearedDuringFreezeSectionEditing() {
        Application application = RuntimeEnvironment.getApplication();
        ResidencyPolicyDraft draft = ResidencyPolicyDraft.from(
                ResidencyPresets.create(PACKAGE_NAME, ResidencyMode.CUSTOM))
                .withFreezePolicy(new FreezePolicy(
                        true, true, true, true, false, 0L, 0L,
                        false, true, false));
        Intent intent = ResidencyPolicyEditorContract.createIntent(
                application,
                PACKAGE_NAME,
                ResidencyPolicyEditorContract.Section.FREEZE,
                draft);
        ActivityController<ResidencyPolicyDetailActivity> controller =
                Robolectric.buildActivity(ResidencyPolicyDetailActivity.class, intent).setup();
        ResidencyPolicyDetailActivity activity = controller.get();

        activity.findViewById(R.id.residency_detail_done).performClick();

        ShadowActivity shadow = Shadow.extract(activity);
        ResidencyPolicyDraft result = ResidencyPolicyEditorContract.readResult(
                shadow.getResultIntent(),
                PACKAGE_NAME,
                ResidencyPolicyEditorContract.Section.FREEZE);
        assertFalse(result.customFreezePolicy().coreExemption());
        controller.destroy();
    }

    @Test
    public void freezeSwitchesUseUnifiedProtectPolarityAndCollapseSubControlsOnFullExemption() {
        ActivityController<ResidencyPolicyDetailActivity> controller =
                controller(ResidencyPolicyEditorContract.Section.FREEZE);
        ResidencyPolicyDetailActivity activity = controller.get();
        MaterialSwitch normal = activity.findViewById(R.id.residency_freeze_normal);
        MaterialSwitch fast = activity.findViewById(R.id.residency_freeze_fast);
        MaterialSwitch full = activity.findViewById(R.id.residency_freeze_full_exemption);

        // Follow-system defaults allow freezing -> block switches start OFF.
        assertFalse(normal.isChecked());
        assertFalse(fast.isChecked());
        assertFalse(activity.hasUnsavedChanges());

        // Turn ON "阻止常规冻结" -> serializes as allowNormalFreeze = false.
        normal.setChecked(true);
        assertTrue(activity.hasUnsavedChanges());
        activity.findViewById(R.id.residency_detail_done).performClick();

        ShadowActivity shadow = Shadow.extract(activity);
        assertEquals(Activity.RESULT_OK, shadow.getResultCode());
        ResidencyPolicyDraft result = ResidencyPolicyEditorContract.readResult(
                shadow.getResultIntent(),
                PACKAGE_NAME,
                ResidencyPolicyEditorContract.Section.FREEZE);
        assertFalse(result.customFreezePolicy().allowNormalFreeze());
        assertTrue(result.customFreezePolicy().allowFastFreeze());
        controller.destroy();

        // Full exemption collapses sub-controls cleanly.
        ActivityController<ResidencyPolicyDetailActivity> second =
                controller(ResidencyPolicyEditorContract.Section.FREEZE);
        ResidencyPolicyDetailActivity secondActivity = second.get();
        ((MaterialSwitch) secondActivity.findViewById(R.id.residency_freeze_full_exemption))
                .setChecked(true);
        assertEquals(View.GONE,
                secondActivity.findViewById(R.id.residency_freeze_sub_controls).getVisibility());
        second.destroy();
    }

    @Test
    public void presetDropdownAppliesSectionPresetAndShowsCustomWhenEditedManually() {
        ActivityController<ResidencyPolicyDetailActivity> controller =
                controller(ResidencyPolicyEditorContract.Section.KILL);
        ResidencyPolicyDetailActivity activity = controller.get();
        CenteredDropdownTextView selector =
                activity.findViewById(R.id.residency_detail_preset_selector);
        assertEquals(2, selector.getAdapter().getCount());

        // Select "跟随系统" (index 0) -> all kill switches off.
        selector.getOnItemClickListener().onItemClick(null, null, 0, 0);
        assertFalse(((MaterialSwitch) activity.findViewById(R.id.residency_kill_power)).isChecked());
        assertEquals(activity.getString(R.string.residency_preset_follow_system),
                selector.getText().toString());

        // Select "全面保护" (index 1) from dropdown -> all kill switches on.
        selector.getOnItemClickListener().onItemClick(null, null, 1, 1);
        assertTrue(((MaterialSwitch) activity.findViewById(R.id.residency_kill_power)).isChecked());
        assertTrue(((MaterialSwitch) activity.findViewById(R.id.residency_kill_process)).isChecked());
        assertEquals(activity.getString(R.string.residency_preset_full_protection),
                selector.getText().toString());

        // Manually uncheck one switch -> dropdown text switches to "自定义".
        ((MaterialSwitch) activity.findViewById(R.id.residency_kill_process)).setChecked(false);
        assertEquals(activity.getString(R.string.residency_preset_custom),
                selector.getText().toString());
        controller.destroy();

        // Refreeze hides redundant preset card because its 3 radio options already map 1:1.
        ActivityController<ResidencyPolicyDetailActivity> refreezeController =
                controller(ResidencyPolicyEditorContract.Section.REFREEZE);
        assertEquals(View.GONE, refreezeController.get()
                .findViewById(R.id.residency_detail_preset_card).getVisibility());
        refreezeController.destroy();
    }

    @Test
    public void customFreezeTimingAndWakeThrottleAutoFillDefaultsAndBatchValidateAllFields() {
        ActivityController<ResidencyPolicyDetailActivity> freezeController =
                controller(ResidencyPolicyEditorContract.Section.FREEZE);
        ResidencyPolicyDetailActivity freezeActivity = freezeController.get();
        ((MaterialSwitch) freezeActivity.findViewById(R.id.residency_freeze_custom_timing))
                .setChecked(true);
        assertText(freezeActivity, R.id.residency_freeze_prepare_value, "60");
        assertText(freezeActivity, R.id.residency_freeze_execute_value, "60");

        // Clear both fields and submit -> BOTH TextInputLayouts receive errors in one pass.
        ((TextInputEditText) freezeActivity.findViewById(R.id.residency_freeze_prepare_value))
                .setText("");
        ((TextInputEditText) freezeActivity.findViewById(R.id.residency_freeze_execute_value))
                .setText("0");
        freezeActivity.findViewById(R.id.residency_detail_done).performClick();
        TextInputLayout prepareLayout =
                freezeActivity.findViewById(R.id.residency_freeze_prepare_layout);
        TextInputLayout executeLayout =
                freezeActivity.findViewById(R.id.residency_freeze_execute_layout);
        assertTrue(prepareLayout.getError() != null && prepareLayout.getError().length() > 0);
        assertTrue(executeLayout.getError() != null && executeLayout.getError().length() > 0);
        freezeController.destroy();

        ActivityController<ResidencyPolicyDetailActivity> wakeController =
                controller(ResidencyPolicyEditorContract.Section.WAKE);
        ResidencyPolicyDetailActivity wakeActivity = wakeController.get();
        CenteredDropdownTextView packetSelector =
                wakeActivity.findViewById(R.id.residency_packet_selector);
        CenteredDropdownTextView alarmSelector =
                wakeActivity.findViewById(R.id.residency_alarm_selector);
        packetSelector.getOnItemClickListener().onItemClick(null, null, 1, 1);
        alarmSelector.getOnItemClickListener().onItemClick(null, null, 1, 1);
        assertText(wakeActivity, R.id.residency_packet_cooldown_value, "300");
        assertText(wakeActivity, R.id.residency_alarm_cooldown_value, "900");
        assertEquals(wakeActivity.getString(R.string.residency_wake_throttle),
                packetSelector.getText().toString());
        assertEquals(wakeActivity.getString(R.string.residency_wake_throttle),
                alarmSelector.getText().toString());
        wakeController.destroy();
    }

    private static ActivityController<ResidencyPolicyDetailActivity> controller(
            ResidencyPolicyEditorContract.Section section) {
        Application application = RuntimeEnvironment.getApplication();
        ResidencyPolicyDraft draft = ResidencyPolicyDraft.from(
                ResidencyPresets.create(PACKAGE_NAME, ResidencyMode.CUSTOM));
        Intent intent = ResidencyPolicyEditorContract.createIntent(
                application, PACKAGE_NAME, section, draft);
        return Robolectric.buildActivity(ResidencyPolicyDetailActivity.class, intent).setup();
    }

    private static void assertText(Activity activity, int id, String expected) {
        TextInputEditText input = activity.findViewById(id);
        assertEquals(expected, input.getText().toString());
    }
}
