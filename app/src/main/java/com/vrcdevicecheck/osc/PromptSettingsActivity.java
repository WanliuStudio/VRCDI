package com.vrcdevicecheck.osc;

import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.vrcdevicecheck.osc.theme.ThemeManager;
import com.vrcdevicecheck.osc.translate.DeepSeekClient;
import com.vrcdevicecheck.osc.translate.TranslateService;
import com.vrcdevicecheck.osc.translate.TranslateSettings;

/**
 * 自定义翻译提示词独立页面。
 *
 * 从翻译设置页最底部的按钮进入，和主设置页分开，避免在主设置页里滑到就误改提示词。
 * 正向（我说的话 → 外语，发到 Chatbox）与反向（游戏里别人的话 → 我的语言，显示在悬浮窗）各一份；
 * 留空/点「恢复默认」= 用内置提示词（内置模板也显示在输入框里，可直接改）。
 */
public class PromptSettingsActivity extends BaseActivity {

    private TranslateSettings ts;
    private EditText forwardInput;
    private EditText reverseInput;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.translate_prompt_page_title);
        ts = new TranslateSettings(this);
        buildUi();
        ThemeManager.apply(this);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(14);
        root.setPadding(padding, padding, padding, padding);
        scroll.addView(root);

        TextView note = new TextView(this);
        note.setTextSize(12f);
        note.setTextColor(getColor(R.color.text_secondary));
        note.setLineSpacing(dp(2), 1f);
        note.setText(R.string.translate_prompt_note);
        root.addView(note);

        TextView forwardLabel = new TextView(this);
        forwardLabel.setTextSize(12f);
        forwardLabel.setTextColor(getColor(R.color.text_primary));
        forwardLabel.setText(R.string.translate_prompt_forward_label);
        root.addView(forwardLabel, topMargin(10));

        forwardInput = makePromptInput(6);
        forwardInput.setText(promptDisplay(ts.getForwardPrompt(), DeepSeekClient.DEFAULT_FORWARD_PROMPT));
        root.addView(forwardInput, matchWrap());

        TextView reverseLabel = new TextView(this);
        reverseLabel.setTextSize(12f);
        reverseLabel.setTextColor(getColor(R.color.text_primary));
        reverseLabel.setText(R.string.translate_prompt_reverse_label);
        root.addView(reverseLabel, topMargin(10));

        reverseInput = makePromptInput(5);
        reverseInput.setText(promptDisplay(ts.getReversePrompt(), DeepSeekClient.DEFAULT_REVERSE_PROMPT));
        root.addView(reverseInput, matchWrap());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button savePrompt = new Button(this);
        savePrompt.setText(R.string.translate_prompt_save);
        savePrompt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                savePrompts();
            }
        });
        row.addView(savePrompt, weightWrap(1f));

        Button resetPrompt = new Button(this);
        resetPrompt.setText(R.string.translate_prompt_reset);
        resetPrompt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                resetPrompts();
            }
        });
        row.addView(resetPrompt, weightWrap(1f));
        root.addView(row, topMargin(8));

        setContentView(scroll);
    }

    private EditText makePromptInput(int minLines) {
        EditText input = new EditText(this);
        input.setTextSize(12f);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setHorizontallyScrolling(false);
        input.setMinLines(minLines);
        input.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        return input;
    }

    /** 提示词输入框显示的内容：自定义非空显示自定义，否则显示内置默认模板 */
    private static String promptDisplay(String custom, String template) {
        return custom == null || custom.isEmpty() ? template : custom;
    }

    private static String textOf(EditText input) {
        if (input == null || input.getText() == null) return "";
        return input.getText().toString().trim();
    }

    private void savePrompts() {
        String fwd = textOf(forwardInput);
        String rev = textOf(reverseInput);
        // 和内置模板一模一样就当作「默认」，避免以后改进默认提示词时用户还卡在旧版
        ts.setForwardPrompt(DeepSeekClient.DEFAULT_FORWARD_PROMPT.equals(fwd) ? "" : fwd);
        ts.setReversePrompt(DeepSeekClient.DEFAULT_REVERSE_PROMPT.equals(rev) ? "" : rev);
        TranslateService.onSettingsChanged();
        toast(getString(R.string.translate_prompt_saved));
    }

    private void resetPrompts() {
        ts.setForwardPrompt("");
        ts.setReversePrompt("");
        if (forwardInput != null) forwardInput.setText(DeepSeekClient.DEFAULT_FORWARD_PROMPT);
        if (reverseInput != null) reverseInput.setText(DeepSeekClient.DEFAULT_REVERSE_PROMPT);
        TranslateService.onSettingsChanged();
        toast(getString(R.string.translate_prompt_reset_done));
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
