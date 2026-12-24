package hexacloud.core.tui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import dev.watashi.tui4j.msg.KeyMsg;
import dev.watashi.tui4j.msg.Msg;
import dev.watashi.tui4j.view.View;
import dev.watashi.tui4j.widget.Modal;
import dev.watashi.tui4j.widget.TextInput;

/**
 * A sequential in-TUI prompt flow rendered as a modal dialog with a
 * {@link TextInput}, replacing the old blocking line-reader prompts that
 * had to leave raw mode for every question.
 *
 * <p>Each step collects one answer; {@code /cancel} or Esc aborts, matching
 * the previous behavior. When the last step is answered the completion
 * callback runs and its message is shown until Enter is pressed. A flow may
 * chain into a follow-up flow (for example create-cluster into gateway
 * setup).
 */
public final class TuiPrompt {

    /** One question in a flow. */
    public record Step(String key, String label, String initialValue, boolean masked) {
        public Step(String key, String label) {
            this(key, label, "", false);
        }

        public Step(String key, String label, String initialValue) {
            this(key, label, initialValue, false);
        }
    }

    /** Outcome of a finished flow: message to show plus optional next flow. */
    public record Outcome(String message, TuiPrompt next) {
        public static Outcome message(String message) {
            return new Outcome(message, null);
        }

        public static Outcome next(TuiPrompt next) {
            return new Outcome(null, next);
        }
    }

    private final String title;

    private final List<String> introLines;

    private final List<Step> steps;

    private final Function<Map<String, String>, Outcome> onComplete;

    private int stepIndex;

    private final Map<String, String> answers = new LinkedHashMap<>();

    private TextInput.State input;

    private String resultMessage;

    private boolean finished;

    private TuiPrompt nextFlow;

    public TuiPrompt(String title, List<Step> steps,
                     Function<Map<String, String>, Outcome> onComplete) {
        this(title, List.of(), steps, onComplete);
    }

    public TuiPrompt(String title, List<String> introLines, List<Step> steps,
                     Function<Map<String, String>, Outcome> onComplete) {
        this.title = title;
        this.introLines = introLines;
        this.steps = new ArrayList<>(steps);
        this.onComplete = onComplete;
        this.input = inputFor(0);
        if (this.steps.isEmpty()) {
            Outcome outcome = onComplete.apply(answers);
            this.resultMessage = outcome != null ? outcome.message() : "Done.";
            this.nextFlow = outcome != null ? outcome.next() : null;
        }
    }

    private TextInput.State inputFor(int index) {
        if (index >= steps.size()) {
            return TextInput.State.of("", 40).withFocused(true);
        }
        Step step = steps.get(index);
        TextInput.State state = TextInput.State.of("", 40)
                .withValue(step.initialValue())
                .withFocused(true);
        if (step.masked()) {
            state = state.withMask("*");
        }
        return state;
    }

    public boolean isFinished() {
        return finished;
    }

    /** Follow-up flow to open after this one closes, or {@code null}. */
    public TuiPrompt nextFlow() {
        return nextFlow;
    }

    /**
     * Feeds one message into the prompt.
     *
     * @return {@code true} when the prompt consumed the message
     */
    public boolean update(Msg msg) {
        if (finished) {
            return false;
        }
        if (resultMessage != null) {
            if (msg instanceof KeyMsg key && key.is("enter", "esc", "backspace")) {
                finished = true;
            }
            return true;
        }
        if (msg instanceof KeyMsg key) {
            if (key.is("esc")) {
                cancel();
                return true;
            }
            if (key.is("enter")) {
                submit();
                return true;
            }
        }
        input = TextInput.update(input, msg);
        return true;
    }

    private void submit() {
        String value = input.value().trim();
        if (value.equalsIgnoreCase("/cancel")) {
            cancel();
            return;
        }
        Step step = steps.get(stepIndex);
        answers.put(step.key(), value);
        stepIndex++;
        if (stepIndex < steps.size()) {
            input = inputFor(stepIndex);
            return;
        }
        Outcome outcome;
        try {
            outcome = onComplete.apply(answers);
        } catch (Exception e) {
            outcome = Outcome.message("ERROR: " + e.getMessage());
        }
        if (outcome != null && outcome.next() != null && outcome.message() == null) {
            nextFlow = outcome.next();
            finished = true;
        } else {
            resultMessage = outcome != null && outcome.message() != null
                    ? outcome.message() : "Done.";
            if (outcome != null) {
                nextFlow = outcome.next();
            }
        }
    }

    private void cancel() {
        resultMessage = "Operation cancelled.";
    }

    /** Renders the prompt as a modal centered over {@code background}. */
    public View view(View background) {
        List<View> lines = new ArrayList<>();
        for (String intro : introLines) {
            lines.add(View.text(intro));
        }
        if (resultMessage != null) {
            lines.add(View.text(resultMessage));
            lines.add(View.text("Press Enter to continue..."));
        } else {
            Step step = steps.get(stepIndex);
            lines.add(View.text(step.label()));
            lines.add(TextInput.view(input));
            lines.add(View.text("Enter: confirm   Esc or /cancel: abort"));
        }
        View content = View.column(lines.toArray(new View[0]));
        int width = Math.min(76, Math.max(44, background.width() - 8));
        return Modal.view(Modal.State.of(title, content, width), background);
    }
}
