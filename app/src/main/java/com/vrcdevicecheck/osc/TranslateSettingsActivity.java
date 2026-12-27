package com.vrcdevicecheck.osc;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.vrcdevicecheck.osc.theme.ThemeManager;
import com.vrcdevicecheck.osc.translate.DeepSeekClient;
import com.vrcdevicecheck.osc.translate.ModelCatalog;
import com.vrcdevicecheck.osc.translate.TranslateErrors;
import com.vrcdevicecheck.osc.translate.TranslateLog;
import com.vrcdevicecheck.osc.translate.TranslateProvider;
import com.vrcdevicecheck.osc.translate.TranslateService;
import com.vrcdevicecheck.osc.translate.TranslateSettings;

import java.util.ArrayList;
import java.util.List;

/**
 * 语音翻译设置页。
 *
 * 启动语音翻译的要求（按顺序）：
 *  1. 填好 DeepSeek API Key（只存在本机）；
 *  2. 授予录音权限（运行时权限）；
 *  3. 授予悬浮窗权限（SYSTEM_ALERT_WINDOW，跳系统设置授予）；
 *  4. 由本页（可见 Activity）启动 TranslateService——麦克风类型的前台服务必须从可见界面启动。
 *
 * 悬浮球只负责开始/停止录音，不会从后台另起服务。
 */
public class TranslateSettingsActivity extends BaseActivity {

    private static final int REQ_MIC = 3001;

    private TranslateSettings ts;
    private LinearLayout formRoot;
    private Switch enableSwitch;
    private EditText limitInput;
    private TextView permStatus;
    private TextView quotaStatus;
    private TextView logView;
    private ProviderPanel asrPanel;
    private ProviderPanel mtPanel;
    private LinearLayout multiLangBox;
    private TextView multiLangLabel;
    private EditText fallbackKeyInput;
    private CheckBox fallbackMtCheck;
    private CheckBox fallbackAsrCheck;

    private boolean syncingDeepSeekKey;
    private boolean suppressEnable;
    private boolean pendingEnable;
    private boolean waitingOverlay;
    private boolean skipSyncOnce;

    private final Handler main = new Handler(Looper.getMainLooper());

    // ---------------- 生命周期 ----------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.translate_title);
        ts = new TranslateSettings(this);
        TranslateLog.init(this);
        TranslateLog.i("UI", "TranslateSettingsActivity opened");
        buildUi();
        refreshPermissions();
        refreshQuota();
        syncSwitchWithService();
        ThemeManager.apply(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissions();
        refreshQuota();
        refreshLogView();
        if (waitingOverlay) {
            waitingOverlay = false;
            if (pendingEnable && hasMicPermission() && canDrawOverlay()) {
                doEnableService();
            } else if (pendingEnable) {
                pendingEnable = false;
                resetEnableSwitch();
                toast(getString(R.string.translate_err_overlay_permission));
            }
        }
        if (skipSyncOnce) {
            skipSyncOnce = false;
        } else if (!pendingEnable && !suppressEnable) {
            syncSwitchWithService();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_MIC) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        refreshPermissions();
        if (granted) {
            if (pendingEnable) continueAfterMic();
        } else if (pendingEnable) {
            pendingEnable = false;
            resetEnableSwitch();
            toast(getString(R.string.translate_err_no_mic_permission));
        }
    }

    // ---------------- 界面构建 ----------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(14);
        root.setPadding(padding, padding, padding, padding);
        scroll.addView(root);
        formRoot = root;

        // 简介
        TextView intro = new TextView(this);
        intro.setTextSize(12f);
        intro.setTextColor(getColor(R.color.text_secondary));
        intro.setLineSpacing(dp(2), 1f);
        intro.setText(R.string.translate_intro);
        root.addView(intro);

        // ---- 语音转文字服务商 ----
        asrPanel = buildProviderPanel(root, true, R.string.translate_section_asr);
        // ---- 翻译服务商 ----
        mtPanel = buildProviderPanel(root, false, R.string.translate_section_mt);

        TextView keyNote = new TextView(this);
        keyNote.setTextSize(11f);
        keyNote.setTextColor(getColor(R.color.text_secondary));
        keyNote.setLineSpacing(dp(2), 1f);
        keyNote.setText(R.string.translate_key_local_note);
        root.addView(keyNote, topMargin(8));

        // ---- 总开关 ----
        root.addView(sectionTitle(R.string.translate_section_switch), topMargin(16));

        enableSwitch = new Switch(this);
        enableSwitch.setText(R.string.translate_enable_switch);
        enableSwitch.setTextSize(14f);
        enableSwitch.setChecked(ts.isEnabled());
        enableSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (suppressEnable) return;
                if (isChecked) {
                    saveAllPanels();
                    if (!ts.hasAsrKey() || !ts.hasMtKey()) {
                        toast(getString(R.string.translate_enable_need_key));
                        resetEnableSwitch();
                        return;
                    }
                    if (!ts.isAsrConfigured() || !ts.isMtConfigured()) {
                        toast(getString(R.string.translate_err_provider_incomplete));
                        resetEnableSwitch();
                        return;
                    }
                    pendingEnable = true;
                    requestEnableFlow();
                } else {
                    pendingEnable = false;
                    waitingOverlay = false;
                    TranslateLog.i("UI", "user toggled voice translate OFF");
                    TranslateService.stop(TranslateSettingsActivity.this);
                    ts.setEnabled(false);
                }
            }
        });
        root.addView(enableSwitch, topMargin(2));

        // ---- 权限 ----
        permStatus = new TextView(this);
        permStatus.setTextSize(12f);
        permStatus.setTextColor(getColor(R.color.text_secondary));
        permStatus.setLineSpacing(dp(2), 1f);
        root.addView(permStatus, topMargin(6));

        LinearLayout permRow = new LinearLayout(this);
        permRow.setOrientation(LinearLayout.HORIZONTAL);
        Button micButton = new Button(this);
        micButton.setText(R.string.translate_perm_grant_mic);
        micButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasMicPermission()) {
                    toast(getString(R.string.translate_perm_ok_toast));
                } else {
                    pendingEnable = false;
                    requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                }
            }
        });
        permRow.addView(micButton, weightWrap(1f));

        Button overlayButton = new Button(this);
        overlayButton.setText(R.string.translate_perm_grant_overlay);
        overlayButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (canDrawOverlay()) {
                    toast(getString(R.string.translate_perm_ok_toast));
                } else {
                    openOverlaySettings();
                }
            }
        });
        permRow.addView(overlayButton, weightWrap(1f));
        root.addView(permRow, topMargin(2));

        // ---- 语言 ----
        root.addView(sectionTitle(R.string.translate_section_language), topMargin(16));
        addLanguageSpinner(R.string.translate_src_label, TranslateSettings.SRC_CODES,
                ts.getForwardSrc(), new StringSetter() {
                    @Override
                    public void set(String value) {
                        ts.setForwardSrc(value);
                        TranslateService.onSettingsChanged();
                    }
                });
        addLanguageSpinner(R.string.translate_forward_dst_label, TranslateSettings.DST_CODES,
                ts.getForwardDst(), new StringSetter() {
                    @Override
                    public void set(String value) {
                        ts.setForwardDst(value);
                        TranslateService.onSettingsChanged();
                    }
                });
        addLanguageSpinner(R.string.translate_reverse_dst_label, TranslateSettings.DST_CODES,
                ts.getReverseDst(), new StringSetter() {
                    @Override
                    public void set(String value) {
                        ts.setReverseDst(value);
                        TranslateService.onSettingsChanged();
                    }
                });

        // ---- 触发方式 / 灵敏度 / 格式 ----
        root.addView(sectionTitle(R.string.translate_section_trigger), topMargin(16));
        addChoiceSpinner(R.string.translate_trigger_label,
                new int[]{R.string.translate_trigger_auto, R.string.translate_trigger_hold},
                ts.getTriggerMode(), new IntSetter() {
                    @Override
                    public void set(int value) {
                        ts.setTriggerMode(value);
                        TranslateService.onSettingsChanged();
                    }
                });
        addChoiceSpinner(R.string.translate_sensitivity_label,
                new int[]{R.string.translate_sens_high, R.string.translate_sens_mid, R.string.translate_sens_low},
                ts.getSensitivity(), new IntSetter() {
                    @Override
                    public void set(int value) {
                        ts.setSensitivity(value);
                        TranslateService.onSettingsChanged();
                    }
                });
        addChoiceSpinner(R.string.translate_format_label,
                new int[]{R.string.translate_format_translation, R.string.translate_format_bilingual,
                        R.string.translate_format_multilingual},
                ts.getOutputMode(), new IntSetter() {
                    @Override
                    public void set(int value) {
                        ts.setOutputMode(value);
                        updateMultiLangVisibility();
                        TranslateService.onSettingsChanged();
                    }
                });

        // 多语言模式选择：固定顺序 英 → 日 → 韩 → 俄，第一行始终是原文
        multiLangLabel = new TextView(this);
        multiLangLabel.setTextSize(12f);
        multiLangLabel.setTextColor(getColor(R.color.text_secondary));
        multiLangLabel.setLineSpacing(dp(2), 1f);
        multiLangLabel.setText(R.string.translate_multi_langs_label);
        root.addView(multiLangLabel, topMargin(6));

        multiLangBox = new LinearLayout(this);
        multiLangBox.setOrientation(LinearLayout.VERTICAL);
        final List<String> initialMulti = ts.getMultiLangs();
        for (final String code : TranslateSettings.MULTI_LANG_CODES) {
            CheckBox cb = new CheckBox(this);
            cb.setText(TranslateSettings.languageLabel(this, code));
            cb.setTextSize(13f);
            cb.setTextColor(getColor(R.color.text_primary));
            cb.setChecked(initialMulti.contains(code));
            cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    if (!buttonView.isPressed()) return;
                    List<String> selected = new ArrayList<String>();
                    for (int i = 0; i < multiLangBox.getChildCount(); i++) {
                        View child = multiLangBox.getChildAt(i);
                        if (child instanceof CheckBox && ((CheckBox) child).isChecked()) {
                            selected.add(TranslateSettings.MULTI_LANG_CODES[i]);
                        }
                    }
                    if (selected.isEmpty()) {
                        buttonView.setChecked(true);
                        toast(getString(R.string.translate_multi_need_one));
                        return;
                    }
                    ts.setMultiLangs(selected);
                    TranslateService.onSettingsChanged();
                }
            });
            multiLangBox.addView(cb);
        }
        root.addView(multiLangBox, topMargin(2));

        CheckBox pauseReport = new CheckBox(this);
        pauseReport.setText(R.string.translate_pause_report);
        pauseReport.setTextSize(13f);
        pauseReport.setChecked(ts.isPauseReportDuringTranslate());
        pauseReport.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                ts.setPauseReportDuringTranslate(isChecked);
            }
        });
        root.addView(pauseReport, topMargin(4));

        CheckBox reverseChatbox = new CheckBox(this);
        reverseChatbox.setText(R.string.translate_reverse_chatbox);
        reverseChatbox.setTextSize(13f);
        reverseChatbox.setChecked(ts.isReverseToChatbox());
        reverseChatbox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                ts.setReverseToChatbox(isChecked);
            }
        });
        root.addView(reverseChatbox, topMargin(2));

        // ---- 备用方案（默认关闭，固定用 DeepSeek 兜底） ----
        root.addView(sectionTitle(R.string.translate_section_fallback), topMargin(16));

        TextView fallbackNote = new TextView(this);
        fallbackNote.setTextSize(12f);
        fallbackNote.setTextColor(getColor(R.color.text_secondary));
        fallbackNote.setLineSpacing(dp(2), 1f);
        fallbackNote.setText(R.string.translate_fallback_note);
        root.addView(fallbackNote, topMargin(2));

        fallbackKeyInput = new EditText(this);
        fallbackKeyInput.setSingleLine(true);
        fallbackKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        fallbackKeyInput.setTextSize(13f);
        fallbackKeyInput.setHint(R.string.translate_fallback_key_hint);
        fallbackKeyInput.setText(ts.getKey("deepseek"));
        root.addView(fallbackKeyInput, topMargin(6));
        fallbackKeyInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                onDeepSeekKeyEdited(fallbackKeyInput, s == null ? "" : s.toString());
            }
        });

        fallbackMtCheck = new CheckBox(this);
        fallbackMtCheck.setText(R.string.translate_fallback_mt);
        fallbackMtCheck.setTextSize(13f);
        fallbackMtCheck.setChecked(ts.isMtFallbackEnabled());
        fallbackMtCheck.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (!buttonView.isPressed()) return;
                ts.setMtFallbackEnabled(isChecked);
                if (isChecked && ts.getKey("deepseek").isEmpty()) {
                    toast(getString(R.string.translate_fallback_need_key));
                }
                TranslateService.onSettingsChanged();
            }
        });
        root.addView(fallbackMtCheck, topMargin(4));

        fallbackAsrCheck = new CheckBox(this);
        fallbackAsrCheck.setText(R.string.translate_fallback_asr);
        fallbackAsrCheck.setTextSize(13f);
        fallbackAsrCheck.setChecked(ts.isAsrFallbackEnabled());
        fallbackAsrCheck.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (!buttonView.isPressed()) return;
                ts.setAsrFallbackEnabled(isChecked);
                if (isChecked && ts.getKey("deepseek").isEmpty()) {
                    toast(getString(R.string.translate_fallback_need_key));
                }
                TranslateService.onSettingsChanged();
            }
        });
        root.addView(fallbackAsrCheck, topMargin(2));
        updateMultiLangVisibility();

        // ---- 每日额度 ----
        root.addView(sectionTitle(R.string.translate_section_quota), topMargin(16));

        TextView limitLabel = new TextView(this);
        limitLabel.setTextSize(12f);
        limitLabel.setTextColor(getColor(R.color.text_primary));
        limitLabel.setText(R.string.translate_daily_limit_label);
        root.addView(limitLabel);

        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitInput = new EditText(this);
        limitInput.setSingleLine(true);
        limitInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        limitInput.setTextSize(13f);
        limitInput.setText(String.valueOf(ts.getDailyLimit()));
        limitRow.addView(limitInput, weightWrap(1f));

        Button saveLimit = new Button(this);
        saveLimit.setText(R.string.translate_save_limit);
        saveLimit.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String raw = limitInput.getText() == null ? "" : limitInput.getText().toString().trim();
                int value = 0;
                if (!raw.isEmpty()) {
                    try {
                        value = Integer.parseInt(raw);
                    } catch (NumberFormatException e) {
                        value = 0;
                    }
                }
                ts.setDailyLimit(value);
                limitInput.setText(String.valueOf(ts.getDailyLimit()));
                refreshQuota();
                toast(getString(R.string.translate_limit_saved));
            }
        });
        limitRow.addView(saveLimit, weightWrap(1f));
        root.addView(limitRow, topMargin(2));

        quotaStatus = new TextView(this);
        quotaStatus.setTextSize(12f);
        quotaStatus.setTextColor(getColor(R.color.text_secondary));
        root.addView(quotaStatus, topMargin(4));

        // ---- 使用说明 ----
        root.addView(sectionTitle(R.string.translate_section_help), topMargin(16));
        TextView help = new TextView(this);
        help.setTextSize(12f);
        help.setLineSpacing(dp(3), 1f);
        help.setTextColor(getColor(R.color.text_secondary));
        help.setText(R.string.translate_help);
        root.addView(help, topMargin(2));

        // ---- 调试日志 ----
        root.addView(sectionTitle(R.string.translate_section_log), topMargin(18));

        TextView logHint = new TextView(this);
        logHint.setTextSize(11f);
        logHint.setLineSpacing(dp(2), 1f);
        logHint.setTextColor(getColor(R.color.text_secondary));
        logHint.setText(R.string.translate_log_hint);
        root.addView(logHint, topMargin(2));

        LinearLayout logRow1 = new LinearLayout(this);
        logRow1.setOrientation(LinearLayout.HORIZONTAL);
        Button refreshLog = new Button(this);
        refreshLog.setText(R.string.translate_log_refresh);
        refreshLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshLogView();
            }
        });
        logRow1.addView(refreshLog, weightWrap(1f));

        Button copyLog = new Button(this);
        copyLog.setText(R.string.translate_log_copy);
        copyLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyLogToClipboard();
            }
        });
        logRow1.addView(copyLog, weightWrap(1f));
        root.addView(logRow1, topMargin(4));

        LinearLayout logRow2 = new LinearLayout(this);
        logRow2.setOrientation(LinearLayout.HORIZONTAL);
        Button shareLog = new Button(this);
        shareLog.setText(R.string.translate_log_share);
        shareLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                shareLogText();
            }
        });
        logRow2.addView(shareLog, weightWrap(1f));

        Button clearLog = new Button(this);
        clearLog.setText(R.string.translate_log_clear);
        clearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                TranslateLog.clear();
                refreshLogView();
            }
        });
        logRow2.addView(clearLog, weightWrap(1f));
        root.addView(logRow2, topMargin(2));

        logView = new TextView(this);
        logView.setTextSize(10f);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextColor(getColor(R.color.text_secondary));
        logView.setLineSpacing(dp(1), 1f);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(8), dp(8), dp(8), dp(8));
        android.graphics.drawable.GradientDrawable logBg = new android.graphics.drawable.GradientDrawable();
        logBg.setColor(0xFFF7F8FA);
        logBg.setCornerRadius(dp(8));
        logBg.setStroke(dp(1), 0xFFE2E6EA);
        logView.setBackground(logBg);
        root.addView(logView, topMargin(6));
        refreshLogView();

        // ---- 自定义提示词入口（放到最里面，点进单独页面编辑，避免误触） ----
        Button promptEntry = new Button(this);
        promptEntry.setText(R.string.translate_prompt_entry);
        promptEntry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveAllPanels();
                startActivity(new Intent(TranslateSettingsActivity.this, PromptSettingsActivity.class));
            }
        });
        root.addView(promptEntry, topMargin(20));

        setContentView(scroll);
    }

    private void refreshLogView() {
        if (logView == null) return;
        String text = TranslateLog.tail(120);
        logView.setText(text.isEmpty() ? getString(R.string.translate_log_empty) : text);
    }

    private void copyLogToClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            cm.setPrimaryClip(ClipData.newPlainText("VRCDI translate log", TranslateLog.exportText()));
            toast(getString(R.string.translate_log_copied));
        } catch (Throwable t) {
            toast(getString(R.string.translate_err_unknown, t.getClass().getSimpleName()));
        }
    }

    private void shareLogText() {
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, "VRCDI translate log");
            send.putExtra(Intent.EXTRA_TEXT, TranslateLog.exportText());
            startActivity(Intent.createChooser(send, getString(R.string.translate_log_share)));
        } catch (Throwable t) {
            toast(getString(R.string.translate_err_unknown, t.getClass().getSimpleName()));
        }
    }

    // ---------------- 启用流程 ----------------

    private void requestEnableFlow() {
        if (!hasMicPermission()) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        continueAfterMic();
    }

    private void continueAfterMic() {
        if (!canDrawOverlay()) {
            waitingOverlay = true;
            openOverlaySettings();
            return;
        }
        doEnableService();
    }

    private void doEnableService() {
        pendingEnable = false;
        ts.setEnabled(true);
        TranslateLog.i("UI", "doEnableService: starting TranslateService (micPerm=" + hasMicPermission()
                + " overlayPerm=" + canDrawOverlay() + ")");
        TranslateService.start(this);
        skipSyncOnce = true;
        suppressEnable = true;
        enableSwitch.setChecked(true);
        suppressEnable = false;
        toast(getString(R.string.translate_started));
    }

    private void resetEnableSwitch() {
        suppressEnable = true;
        enableSwitch.setChecked(false);
        suppressEnable = false;
        ts.setEnabled(false);
    }

    private void syncSwitchWithService() {
        boolean running = TranslateService.isRunning();
        suppressEnable = true;
        enableSwitch.setChecked(running);
        suppressEnable = false;
        if (!running) ts.setEnabled(false);
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean canDrawOverlay() {
        return Settings.canDrawOverlays(this);
    }

    private void openOverlaySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable t2) {
                toast(getString(R.string.translate_err_overlay_permission));
            }
        }
    }

    private void refreshPermissions() {
        String ok = getString(R.string.translate_perm_granted);
        String no = getString(R.string.translate_perm_denied);
        permStatus.setText(getString(R.string.translate_perm_state,
                hasMicPermission() ? ok : no,
                canDrawOverlay() ? ok : no));
    }

    // ---------------- 服务商面板（ASR / 翻译各一个） ----------------

    private final class ProviderPanel {
        final boolean asr;
        final TranslateProvider[] providers;
        Spinner spinner;
        EditText keyInput;
        Spinner modelSpinner;
        Button refreshModelsButton;
        EditText modelInput;
        TextView modelStatus;
        TextView modelLabel;
        EditText baseInput;
        TextView baseLabel;
        TextView testStatus;
        String[] modelOptions = new String[0];
        int modelSpinnerLastPos = -1;
        boolean fetchingModels;
        CheckBox showKey;
        Button saveButton;
        Button testButton;
        // 思考模式（只有翻译面板、且当前服务商支持时显示）
        CheckBox thinkingSwitch;
        TextView thinkingNote;
        LinearLayout thinkingRow;
        Spinner thinkingEffortSpinner;
        String currentId;
        boolean testing;
        boolean suppress;

        ProviderPanel(boolean asr, TranslateProvider[] providers, String currentId) {
            this.asr = asr;
            this.providers = providers;
            this.currentId = currentId;
        }

        TranslateProvider current() {
            return asr ? TranslateProvider.findAsr(currentId) : TranslateProvider.findMt(currentId);
        }
    }

    private ProviderPanel buildProviderPanel(LinearLayout root, final boolean asr, int titleRes) {
        root.addView(sectionTitle(titleRes), topMargin(16));

        TranslateProvider[] providers = asr ? TranslateProvider.ASR : TranslateProvider.MT;
        String currentId = asr ? ts.getAsrProviderId() : ts.getMtProviderId();
        final ProviderPanel panel = new ProviderPanel(asr, providers, currentId);

        // 服务商下拉
        TextView providerLabel = new TextView(this);
        providerLabel.setTextSize(12f);
        providerLabel.setTextColor(getColor(R.color.text_primary));
        providerLabel.setText(R.string.translate_provider_label);
        root.addView(providerLabel, topMargin(4));

        panel.spinner = new Spinner(this);
        String[] labels = new String[providers.length];
        int selected = 0;
        for (int i = 0; i < providers.length; i++) {
            labels[i] = providers[i].label;
            if (providers[i].id.equals(currentId)) selected = i;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        panel.spinner.setAdapter(adapter);
        panel.spinner.setSelection(selected, false);
        root.addView(panel.spinner, matchWrap());

        // Key
        panel.keyInput = new EditText(this);
        panel.keyInput.setSingleLine(true);
        panel.keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        panel.keyInput.setTextSize(13f);
        panel.keyInput.setHint(R.string.translate_key_hint);
        root.addView(panel.keyInput, topMargin(6));
        panel.keyInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if ("deepseek".equals(panel.current().keyId)) {
                    onDeepSeekKeyEdited(panel.keyInput, s == null ? "" : s.toString());
                }
            }
        });

        panel.showKey = new CheckBox(this);
        panel.showKey.setText(R.string.translate_show_key);
        panel.showKey.setTextSize(13f);
        panel.showKey.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                int sel = panel.keyInput.getSelectionEnd();
                panel.keyInput.setInputType(isChecked
                        ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                if (sel >= 0) panel.keyInput.setSelection(Math.min(sel, panel.keyInput.getText().length()));
            }
        });
        root.addView(panel.showKey);

        // 模型：下拉选择（内置常用清单，点「刷新列表」拉服务商 /models 覆盖），末尾「自定义模型…」才需要手输
        panel.modelLabel = new TextView(this);
        panel.modelLabel.setTextSize(12f);
        panel.modelLabel.setTextColor(getColor(R.color.text_primary));
        panel.modelLabel.setText(R.string.translate_model_label);
        root.addView(panel.modelLabel, topMargin(4));

        LinearLayout modelRow = new LinearLayout(this);
        modelRow.setOrientation(LinearLayout.HORIZONTAL);
        modelRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        panel.modelSpinner = new Spinner(this);
        modelRow.addView(panel.modelSpinner, weightWrap(1f));

        panel.refreshModelsButton = new Button(this);
        panel.refreshModelsButton.setText(R.string.translate_model_refresh);
        panel.refreshModelsButton.setTextSize(11f);
        panel.refreshModelsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshModelList(panel);
            }
        });
        modelRow.addView(panel.refreshModelsButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(modelRow, topMargin(2));

        panel.modelSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (panel.suppress) return;
                if (position == panel.modelSpinnerLastPos) return;
                panel.modelSpinnerLastPos = position;
                onModelSelected(panel, position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        panel.modelInput = new EditText(this);
        panel.modelInput.setSingleLine(true);
        panel.modelInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        panel.modelInput.setTextSize(13f);
        root.addView(panel.modelInput, matchWrap());

        panel.modelStatus = new TextView(this);
        panel.modelStatus.setTextSize(11f);
        panel.modelStatus.setTextColor(getColor(R.color.text_secondary));
        root.addView(panel.modelStatus, topMargin(2));

        // Base URL（只有自定义服务商显示）
        panel.baseLabel = new TextView(this);
        panel.baseLabel.setTextSize(12f);
        panel.baseLabel.setTextColor(getColor(R.color.text_primary));
        panel.baseLabel.setText(R.string.translate_base_label);
        root.addView(panel.baseLabel, topMargin(4));

        panel.baseInput = new EditText(this);
        panel.baseInput.setSingleLine(true);
        panel.baseInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        panel.baseInput.setTextSize(13f);
        panel.baseInput.setHint(R.string.translate_base_hint);
        root.addView(panel.baseInput, matchWrap());

        // 思考模式（只在翻译（MT）面板出现；当前服务商不支持时隐藏）
        if (!asr) {
            panel.thinkingSwitch = new CheckBox(this);
            panel.thinkingSwitch.setText(R.string.translate_thinking_switch);
            panel.thinkingSwitch.setTextSize(13f);
            panel.thinkingSwitch.setChecked(ts.isThinkingEnabled());
            panel.thinkingSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    if (panel.suppress) return;
                    ts.setThinkingEnabled(isChecked);
                    updateThinkingUi(panel);
                    TranslateService.onSettingsChanged();
                }
            });
            root.addView(panel.thinkingSwitch, topMargin(6));

            panel.thinkingNote = new TextView(this);
            panel.thinkingNote.setTextSize(11f);
            panel.thinkingNote.setTextColor(getColor(R.color.text_secondary));
            panel.thinkingNote.setLineSpacing(dp(2), 1f);
            panel.thinkingNote.setText(R.string.translate_thinking_note);
            root.addView(panel.thinkingNote, topMargin(2));

            panel.thinkingRow = new LinearLayout(this);
            panel.thinkingRow.setOrientation(LinearLayout.HORIZONTAL);
            panel.thinkingRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView effortLabel = new TextView(this);
            effortLabel.setTextSize(12f);
            effortLabel.setTextColor(getColor(R.color.text_primary));
            effortLabel.setText(R.string.translate_thinking_effort_label);
            panel.thinkingRow.addView(effortLabel, weightWrap(1f));

            panel.thinkingEffortSpinner = new Spinner(this);
            int[] effortLabels = {R.string.translate_thinking_low, R.string.translate_thinking_medium,
                    R.string.translate_thinking_high, R.string.translate_thinking_max};
            String[] effortNames = new String[effortLabels.length];
            int selectedEffort = 0;
            String currentEffort = ts.getThinkingEffort();
            for (int i = 0; i < effortLabels.length; i++) {
                effortNames[i] = getString(effortLabels[i]);
                if (TranslateSettings.THINKING_EFFORTS[i].equals(currentEffort)) selectedEffort = i;
            }
            ArrayAdapter<String> effortAdapter = new ArrayAdapter<String>(this,
                    android.R.layout.simple_spinner_item, effortNames);
            effortAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            panel.thinkingEffortSpinner.setAdapter(effortAdapter);
            panel.thinkingEffortSpinner.setSelection(selectedEffort, false);
            panel.thinkingEffortSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    if (panel.suppress) return;
                    if (position < 0 || position >= TranslateSettings.THINKING_EFFORTS.length) return;
                    ts.setThinkingEffort(TranslateSettings.THINKING_EFFORTS[position]);
                    TranslateService.onSettingsChanged();
                }

                @Override
                public void onNothingSelected(AdapterView<?> parent) {
                }
            });
            panel.thinkingRow.addView(panel.thinkingEffortSpinner, weightWrap(1f));
            root.addView(panel.thinkingRow, topMargin(2));
        }

        // 保存 / 测试
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        panel.saveButton = new Button(this);
        panel.saveButton.setText(R.string.common_save);
        panel.saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                TranslateProvider p = panel.current();
                persistPanel(panel);
                syncSharedKeyField(panel, p.keyId, textOf(panel.keyInput));
                panel.testStatus.setTextColor(getColor(R.color.text_secondary));
                panel.testStatus.setText(R.string.translate_key_saved);
                toast(getString(R.string.translate_key_saved));
            }
        });
        btnRow.addView(panel.saveButton, weightWrap(1f));

        panel.testButton = new Button(this);
        panel.testButton.setText(R.string.translate_test);
        panel.testButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runConnectionTest(panel);
            }
        });
        btnRow.addView(panel.testButton, weightWrap(1f));
        root.addView(btnRow, topMargin(6));

        panel.testStatus = new TextView(this);
        panel.testStatus.setTextSize(12f);
        panel.testStatus.setLineSpacing(dp(2), 1f);
        panel.testStatus.setTextColor(getColor(R.color.text_secondary));
        root.addView(panel.testStatus, topMargin(4));

        // 切换服务商：先保存旧服务商，再载入新服务商
        final int initialPos = selected;
        panel.spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private int lastPos = initialPos;

            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == lastPos) return;
                lastPos = position;
                if (position < 0 || position >= panel.providers.length) return;
                persistPanel(panel);
                panel.currentId = panel.providers[position].id;
                if (asr) ts.setAsrProviderId(panel.currentId);
                else ts.setMtProviderId(panel.currentId);
                TranslateLog.i("UI", "provider switched role=" + (asr ? "asr" : "mt")
                        + " -> " + panel.currentId);
                loadPanel(panel);
                panel.testStatus.setText("");
                TranslateService.onSettingsChanged();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        loadPanel(panel);
        return panel;
    }

    private void loadPanel(ProviderPanel panel) {
        TranslateProvider p = panel.current();
        panel.suppress = true;
        panel.keyInput.setText(ts.getKey(p.keyId));
        if (p.keyHintRes != 0) {
            panel.keyInput.setHint(p.keyHintRes);
        } else if (p.keyOptional) {
            panel.keyInput.setHint(R.string.translate_key_hint_no_key);
        } else {
            panel.keyInput.setHint(getString(R.string.translate_key_hint_for, p.label));
        }
        panel.keyInput.setVisibility(p.keyHidden ? View.GONE : View.VISIBLE);
        panel.showKey.setVisibility(p.keyHidden ? View.GONE : View.VISIBLE);
        if (p.keyHidden) panel.showKey.setChecked(false);
        boolean plainModelInput = p.usesModel && p.modelHintRes != 0; // 例如 Azure 语音识别这个字段填识别语言
        boolean pickerModel = p.usesModel && !plainModelInput;
        panel.modelLabel.setVisibility(p.usesModel ? View.VISIBLE : View.GONE);
        panel.modelSpinner.setVisibility(pickerModel ? View.VISIBLE : View.GONE);
        panel.refreshModelsButton.setVisibility(pickerModel ? View.VISIBLE : View.GONE);
        panel.modelStatus.setVisibility(View.GONE);
        panel.modelStatus.setText("");
        panel.modelInput.setVisibility(View.GONE);
        if (plainModelInput) {
            panel.modelInput.setVisibility(View.VISIBLE);
            panel.modelInput.setHint(p.modelHintRes);
            panel.modelInput.setText(ts.getModelOverride(p.id));
        } else if (pickerModel) {
            populateModelSpinner(panel, ts.effectiveModel(p));
        }
        panel.baseLabel.setVisibility(p.custom ? View.VISIBLE : View.GONE);
        panel.baseInput.setVisibility(p.custom ? View.VISIBLE : View.GONE);
        panel.baseInput.setText(p.custom ? ts.getBaseUrlOverride(p.id) : "");
        if (!panel.asr && panel.thinkingSwitch != null) {
            panel.thinkingSwitch.setChecked(ts.isThinkingEnabled());
            String effort = ts.getThinkingEffort();
            int effortIndex = 0;
            for (int i = 0; i < TranslateSettings.THINKING_EFFORTS.length; i++) {
                if (TranslateSettings.THINKING_EFFORTS[i].equals(effort)) effortIndex = i;
            }
            panel.thinkingEffortSpinner.setSelection(effortIndex, false);
        }
        panel.suppress = false;
        if (!panel.asr) updateThinkingUi(panel);
    }

    /** 思考模式控件只在「翻译服务商支持思考」时出现；档位只在开关打开时出现 */
    private void updateThinkingUi(ProviderPanel panel) {
        if (panel == null || panel.asr || panel.thinkingSwitch == null) return;
        boolean supported = panel.current().supportsThinking();
        boolean on = supported && ts.isThinkingEnabled();
        panel.thinkingSwitch.setVisibility(supported ? View.VISIBLE : View.GONE);
        panel.thinkingNote.setVisibility(supported ? View.VISIBLE : View.GONE);
        panel.thinkingRow.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** 用「内置/缓存列表 + 自定义…」填充模型下拉；current 不在列表里时自动选中「自定义」并显示输入框 */
    private void populateModelSpinner(ProviderPanel panel, String current) {
        TranslateProvider p = panel.current();
        List<String> opts = ModelCatalog.options(p.id, p.model, ts.getCachedModels(p.id), current);
        panel.modelOptions = opts.toArray(new String[0]);
        String[] labels = new String[panel.modelOptions.length + 1];
        int selected = panel.modelOptions.length; // 默认落在“自定义”
        for (int i = 0; i < panel.modelOptions.length; i++) {
            labels[i] = panel.modelOptions[i];
            if (panel.modelOptions[i].equals(current)) selected = i;
        }
        labels[panel.modelOptions.length] = getString(R.string.translate_model_custom);
        boolean wasSuppress = panel.suppress;
        panel.suppress = true;
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        panel.modelSpinner.setAdapter(adapter);
        panel.modelSpinner.setSelection(selected, false);
        panel.modelSpinnerLastPos = selected;
        boolean custom = selected == panel.modelOptions.length;
        panel.modelInput.setVisibility(custom ? View.VISIBLE : View.GONE);
        if (custom) {
            panel.modelInput.setHint(p.model.isEmpty()
                    ? R.string.translate_model_required_hint : R.string.translate_model_custom_hint);
            panel.modelInput.setText(current == null ? "" : current);
        } else {
            panel.modelInput.setText("");
        }
        panel.suppress = wasSuppress;
    }

    /** 下拉选了某一项：选的是模型就直接存下来；选“自定义…”才露出手输框 */
    private void onModelSelected(ProviderPanel panel, int position) {
        TranslateProvider p = panel.current();
        if (position == panel.modelOptions.length) {
            panel.modelInput.setVisibility(View.VISIBLE);
            panel.modelInput.setHint(p.model.isEmpty()
                    ? R.string.translate_model_required_hint : R.string.translate_model_custom_hint);
            panel.modelInput.setText(ts.getModelOverride(p.id));
            panel.modelInput.requestFocus();
        } else if (position >= 0 && position < panel.modelOptions.length) {
            panel.modelInput.setVisibility(View.GONE);
            ts.setModelOverride(p.id, panel.modelOptions[position]);
            TranslateService.onSettingsChanged();
        }
    }

    /** 面板当前生效的模型值（手输框 / 下拉选项 / 已存值） */
    private String currentModelValue(ProviderPanel panel) {
        TranslateProvider p = panel.current();
        if (p.modelHintRes != 0) return textOf(panel.modelInput);
        if (panel.modelSpinner != null && panel.modelOptions != null
                && panel.modelSpinner.getSelectedItemPosition() == panel.modelOptions.length) {
            return textOf(panel.modelInput);
        }
        int pos = panel.modelSpinner == null ? -1 : panel.modelSpinner.getSelectedItemPosition();
        if (panel.modelOptions != null && pos >= 0 && pos < panel.modelOptions.length) {
            return panel.modelOptions[pos];
        }
        return ts.getModelOverride(p.id);
    }

    /** 点「刷新列表」：用当前 Key/Base URL 拉服务商 /models，成功后缓存并重填下拉 */
    private void refreshModelList(final ProviderPanel panel) {
        final TranslateProvider p = panel.current();
        if (panel.fetchingModels) return;
        persistPanel(panel);
        final String base = ts.effectiveBaseUrl(p);
        final String key = ts.getKeyFor(p);
        if (!p.keyOptional && key.isEmpty()) {
            panel.modelStatus.setVisibility(View.VISIBLE);
            panel.modelStatus.setTextColor(getColor(R.color.err));
            panel.modelStatus.setText(R.string.translate_err_no_key);
            return;
        }
        if (!p.custom && base.isEmpty()) {
            panel.modelStatus.setVisibility(View.VISIBLE);
            panel.modelStatus.setTextColor(getColor(R.color.err));
            panel.modelStatus.setText(R.string.translate_err_provider_incomplete);
            return;
        }
        panel.fetchingModels = true;
        panel.refreshModelsButton.setEnabled(false);
        panel.modelStatus.setVisibility(View.VISIBLE);
        panel.modelStatus.setTextColor(getColor(R.color.text_secondary));
        panel.modelStatus.setText(R.string.translate_models_fetching);
        TranslateLog.i("UI", "fetch models start provider=" + p.id + " base=" + base);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<String> list = null;
                String err = null;
                try {
                    list = DeepSeekClient.listModels(p, base, key);
                } catch (DeepSeekClient.ApiException e) {
                    err = TranslateErrors.apiError(TranslateSettingsActivity.this, e);
                } catch (Throwable t) {
                    err = getString(R.string.translate_err_unknown, t.getClass().getSimpleName());
                }
                final List<String> fList = list;
                final String fErr = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        panel.fetchingModels = false;
                        panel.refreshModelsButton.setEnabled(true);
                        if (panel.current() != p) return;
                        if (fList != null && !fList.isEmpty()) {
                            ts.setCachedModels(p.id, fList);
                            populateModelSpinner(panel, ts.effectiveModel(p));
                            panel.modelStatus.setTextColor(getColor(R.color.ok));
                            panel.modelStatus.setText(getString(R.string.translate_models_fetched, fList.size()));
                            TranslateLog.i("UI", "fetch models ok provider=" + p.id + " count=" + fList.size());
                        } else {
                            panel.modelStatus.setTextColor(getColor(R.color.err));
                            panel.modelStatus.setText(getString(R.string.translate_models_fetch_failed,
                                    fErr == null ? getString(R.string.translate_err_unknown, "") : fErr));
                            TranslateLog.w("UI", "fetch models failed provider=" + p.id + " err=" + fErr);
                        }
                    }
                });
            }
        }, "vrcdi-models").start();
    }

    private void persistPanel(ProviderPanel panel) {
        if (panel == null) return;
        TranslateProvider p = panel.current();
        String key = textOf(panel.keyInput);
        ts.setKey(p.keyId, key);
        panel.keyInput.setText(key);
        if (p.usesModel) ts.setModelOverride(p.id, currentModelValue(panel));
        if (p.custom) ts.setBaseUrlOverride(p.id, textOf(panel.baseInput));
    }

    /** 同一家厂商共用一个 Key：保存后把另一个面板里同厂商的 Key 输入框也同步掉 */
    private void syncSharedKeyField(ProviderPanel source, String keyId, String value) {
        ProviderPanel other = source == asrPanel ? mtPanel : asrPanel;
        if (other == null) return;
        if (keyId.equals(other.current().keyId)) {
            other.suppress = true;
            other.keyInput.setText(value);
            other.suppress = false;
        }
    }

    private void saveAllPanels() {
        persistPanel(asrPanel);
        persistPanel(mtPanel);
        if (fallbackKeyInput != null) {
            ts.setKey("deepseek", textOf(fallbackKeyInput));
        }
    }

    /** 正文提示：多语言选项只在“原文 + 多语言”模式下显示 */
    private void updateMultiLangVisibility() {
        if (multiLangBox == null || multiLangLabel == null) return;
        int vis = ts.getOutputMode() == TranslateSettings.MODE_MULTILINGUAL ? View.VISIBLE : View.GONE;
        multiLangLabel.setVisibility(vis);
        multiLangBox.setVisibility(vis);
    }

    /**
     * DeepSeek Key 是按厂商共享的：ASH/翻译面板选了 DeepSeek、或备用方案输入框里的改动，
     * 都实时同步到其它 DeepSeek 输入框与存储，避免两边不一致。
     */
    private void onDeepSeekKeyEdited(EditText source, String raw) {
        if (syncingDeepSeekKey) return;
        String value = raw == null ? "" : raw.trim();
        syncingDeepSeekKey = true;
        ts.setKey("deepseek", value);
        if (fallbackKeyInput != null && fallbackKeyInput != source
                && !value.equals(textOf(fallbackKeyInput))) {
            fallbackKeyInput.setText(value);
        }
        if (asrPanel != null && asrPanel.keyInput != source
                && "deepseek".equals(asrPanel.current().keyId)
                && !value.equals(textOf(asrPanel.keyInput))) {
            asrPanel.keyInput.setText(value);
        }
        if (mtPanel != null && mtPanel.keyInput != source
                && "deepseek".equals(mtPanel.current().keyId)
                && !value.equals(textOf(mtPanel.keyInput))) {
            mtPanel.keyInput.setText(value);
        }
        syncingDeepSeekKey = false;
    }

    private static String textOf(EditText input) {
        if (input == null || input.getText() == null) return "";
        return input.getText().toString().trim();
    }

    @Override
    protected void onPause() {
        saveAllPanels();
        super.onPause();
    }

    private void runConnectionTest(final ProviderPanel panel) {
        if (panel.testing) return;
        persistPanel(panel);
        syncSharedKeyField(panel, panel.current().keyId, textOf(panel.keyInput));
        final TranslateProvider p = panel.current();
        final String key = ts.getKeyFor(p);
        final String base = ts.effectiveBaseUrl(p);
        final String model = ts.effectiveModel(p);
        if (key.isEmpty() && !p.keyOptional) {
            panel.testStatus.setTextColor(getColor(R.color.err));
            panel.testStatus.setText(R.string.translate_err_no_key);
            return;
        }
        if (!ts.isProviderConfigured(p)) {
            panel.testStatus.setTextColor(getColor(R.color.err));
            panel.testStatus.setText(R.string.translate_err_provider_incomplete);
            return;
        }
        panel.testing = true;
        panel.testButton.setEnabled(false);
        panel.testStatus.setTextColor(getColor(R.color.text_secondary));
        panel.testStatus.setText(R.string.translate_testing);
        TranslateLog.i("UI", "connection test started role=" + (panel.asr ? "asr" : "mt")
                + " provider=" + p.id + " base=" + base + " model=" + model);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final long start = SystemClock.uptimeMillis();
                String message;
                int color = getColor(R.color.ok);
                try {
                    long cost;
                    if (panel.asr) {
                        String heard = DeepSeekClient.testAsr(p, base, model, key);
                        cost = SystemClock.uptimeMillis() - start;
                        message = heard.isEmpty()
                                ? getString(R.string.translate_test_asr_ok, cost)
                                : getString(R.string.translate_test_asr_ok_text, cost, heard);
                    } else {
                        String translated = DeepSeekClient.testConnection(p, base, model, key);
                        cost = SystemClock.uptimeMillis() - start;
                        message = getString(R.string.translate_test_ok, translated, cost);
                    }
                    // 隐私：不把识别/翻译文本写进可分享的日志
                    TranslateLog.i("UI", "connection test ok role=" + (panel.asr ? "asr" : "mt")
                            + " provider=" + p.id + " in " + cost + "ms");
                } catch (DeepSeekClient.ApiException e) {
                    message = getString(R.string.translate_test_fail, TranslateErrors.apiError(TranslateSettingsActivity.this, e));
                    color = getColor(R.color.err);
                    TranslateLog.e("UI", "connection test failed provider=" + p.id + " kind=" + DeepSeekClient.kindName(e.kind)
                            + " http=" + e.httpCode + " detail=" + e.detail, e);
                } catch (Throwable t) {
                    message = getString(R.string.translate_test_fail,
                            getString(R.string.translate_err_unknown, t.getClass().getSimpleName()));
                    color = getColor(R.color.err);
                    TranslateLog.e("UI", "connection test unexpected error provider=" + p.id, t);
                }
                final String fMessage = message;
                final int fColor = color;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        panel.testing = false;
                        panel.testButton.setEnabled(true);
                        panel.testStatus.setTextColor(fColor);
                        panel.testStatus.setText(fMessage);
                    }
                });
            }
        }, "vrcdi-translate-test").start();
    }

    // ---------------- 额度 ----------------

    private void refreshQuota() {
        int used = ts.getUsedToday();
        int limit = ts.getDailyLimit();
        if (limit <= 0) {
            quotaStatus.setText(getString(R.string.translate_quota_unlimited, used));
        } else {
            quotaStatus.setText(getString(R.string.translate_quota_status, used, limit));
        }
    }

    // ---------------- 控件辅助 ----------------

    private interface StringSetter {
        void set(String value);
    }

    private interface IntSetter {
        void set(int value);
    }

    private void addLanguageSpinner(int labelRes, String[] codes, String current, final StringSetter setter) {
        final String[] labels = new String[codes.length];
        int selected = 0;
        for (int i = 0; i < codes.length; i++) {
            labels[i] = TranslateSettings.languageLabel(this, codes[i]);
            if (codes[i].equals(current)) selected = i;
        }
        final String[] values = codes;
        addSpinner(labelRes, labels, selected, new IntSetter() {
            @Override
            public void set(int value) {
                if (value >= 0 && value < values.length) setter.set(values[value]);
            }
        });
    }

    private void addChoiceSpinner(int labelRes, int[] labelResIds, int selected, final IntSetter setter) {
        final String[] labels = new String[labelResIds.length];
        for (int i = 0; i < labelResIds.length; i++) labels[i] = getString(labelResIds[i]);
        final int[] indexValues = new int[labelResIds.length];
        for (int i = 0; i < indexValues.length; i++) indexValues[i] = i;
        addSpinner(labelRes, labels, selected, new IntSetter() {
            @Override
            public void set(int value) {
                if (value >= 0 && value < indexValues.length) setter.set(indexValues[value]);
            }
        });
    }

    private void addSpinner(int labelRes, String[] labels, int selected, final IntSetter setter) {
        TextView label = new TextView(this);
        label.setTextSize(12f);
        label.setTextColor(getColor(R.color.text_primary));
        label.setText(labelRes);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.topMargin = dp(8);
        formRoot.addView(label, labelParams);

        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(selected, false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private int lastPos = selected;

            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                // 初始布局也会回调一次，只有位置真的变了才算用户操作
                if (position == lastPos) return;
                lastPos = position;
                setter.set(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        formRoot.addView(spinner, matchWrap());
    }

    private TextView sectionTitle(int resId) {
        TextView tv = new TextView(this);
        tv.setText(resId);
        tv.setTextSize(15f);
        tv.getPaint().setFakeBoldText(true);
        tv.setTextColor(getColor(R.color.text_primary));
        return tv;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weightWrap(float weight) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private LinearLayout.LayoutParams topMargin(int dp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(dp);
        return params;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
