package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.DecideRequest;
import org.liberationdata.fornax.api.Decision;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.LabelScore;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A decision's checks, prompt, engine request, runs and probabilities: what in-process, a server and its client share. */
class DecisionsTest {

    private static final List<String> LABELS = List.of("bug", "feature", "question");
    private static final DecideRequest OK = DecideRequest.of("Classify the issue.", "The app crashes.", LABELS);

    /** A PNG's signature and header alone, of this size: what the checks read. */
    private static Image png(int width, int height) {
        return Image.of(ByteBuffer.allocate(33).putLong(0x89504E470D0A1A0AL).putInt(13).putInt(0x49484452).putInt(width)
                .putInt(height).put((byte) 8).put((byte) 6).put((byte) 0).put((byte) 0).put((byte) 0).putInt(0).array());
    }

    private static String refusal(DecideRequest r) {
        return assertThrows(IllegalArgumentException.class, () -> Requests.decide(r)).getMessage();
    }

    @Test
    void refusesWhatTheServerRefusesBeforeAnythingIsSent() {
        assertSame(OK, Requests.decide(OK));
        assertEquals("instruction must be a non-empty string", refusal(DecideRequest.of(" ", "x", LABELS)));
        assertEquals("input must be a non-empty string", refusal(DecideRequest.of("i", "", LABELS)));
        assertEquals("instruction can be at most 32768 characters",
                refusal(DecideRequest.of("a".repeat(Requests.MAX_DECIDE_TEXT + 1), "x", LABELS)));
        Requests.decide(DecideRequest.of("a".repeat(Requests.MAX_DECIDE_TEXT), "b".repeat(Requests.MAX_DECIDE_TEXT), LABELS));
        assertEquals("input can be at most 32768 characters",
                refusal(DecideRequest.of("i", "a".repeat(Requests.MAX_DECIDE_TEXT + 1), LABELS)));
        assertEquals("input has a NUL character in it", refusal(DecideRequest.of("i", "a\0b", LABELS)));
        assertEquals("instruction has a NUL character in it", refusal(DecideRequest.of("i\0", "a", LABELS)));
        String count = "labels must be an array of 2 to 64 strings";
        assertEquals(count, refusal(DecideRequest.of("i", "x", List.of("one"))));
        List<String> many = new ArrayList<>();
        for (int i = 0; i < Requests.MAX_DECIDE_LABELS + 1; i++) many.add("l" + i);
        assertEquals(count, refusal(DecideRequest.of("i", "x", many)));
        Requests.decide(DecideRequest.of("i", "x", many.subList(0, Requests.MAX_DECIDE_LABELS)));
        assertEquals("labels has bug twice: each label is given once", refusal(DecideRequest.of("i", "x", List.of("bug", "bug"))));
        assertEquals("labels can't have an empty label", refusal(DecideRequest.of("i", "x", List.of("bug", " "))));
        assertEquals("a label can be at most 256 characters",
                refusal(DecideRequest.of("i", "x", List.of("bug", "a".repeat(Requests.MAX_DECIDE_LABEL + 1)))));
        assertEquals("labels has a NUL character in it", refusal(DecideRequest.of("i", "x", List.of("bug", "a\0"))));
        assertEquals("system must be a non-empty string", refusal(OK.withSystem("")));
        assertEquals("system can be at most 32768 characters", refusal(OK.withSystem("a".repeat(Requests.MAX_DECIDE_TEXT + 1))));
        assertEquals(OK, Requests.decide(OK.withSystem("S").withSystem(null)), "null is no system");
        // images: PNGs, at most 64 megapixels in all, as a chat's
        Requests.decide(OK.withImage(png(8192, 4096)).withImage(png(8192, 4096)));
        assertEquals("the images can have at most 67 megapixels in all; scale them down",
                refusal(OK.withImage(png(8192, 4096)).withImage(png(8192, 4096)).withImage(png(1, 1))));
        assertEquals("an image must be a PNG's bytes (Image.of reads one)", refusal(OK.withImage(new Image(new byte[4], 1, 1))));
    }

    @Test
    void aCallIsRefusedInOrderTheTraitThenTheRequestsThenImagesToAModelThatSeesNone() {
        Set<Capability> chat = EnumSet.of(Capability.CHAT, Capability.DECIDE);
        java.util.function.Consumer<Capability> need = c -> {
            if (!chat.contains(c)) throw new UnsupportedCapabilityException("m", c, chat);
        };
        assertEquals(List.of(OK, OK), Requests.decide(List.of(OK, OK), need));
        assertEquals("inputs can't be empty", assertThrows(IllegalArgumentException.class,
                () -> Requests.decide(List.of(), need)).getMessage());
        assertEquals("inputs can have at most 256 items; split it into several requests", assertThrows(IllegalArgumentException.class,
                () -> Requests.decide(Collections.nCopies(Requests.MAX_DECIDE_REQUESTS + 1, OK), need)).getMessage());
        Requests.decide(Collections.nCopies(Requests.MAX_DECIDE_REQUESTS, OK), need);
        // the request before the images: a bad one with an image is refused as bad, not for want of VISION
        assertThrows(IllegalArgumentException.class, () -> Requests.decide(List.of(DecideRequest.of("", "x", LABELS)
                .withImage(png(2, 2))), need));
        assertEquals(Capability.VISION, assertThrows(UnsupportedCapabilityException.class,
                () -> Requests.decide(List.of(OK, OK.withImage(png(2, 2))), need)).asked());
        assertEquals(Capability.DECIDE, assertThrows(UnsupportedCapabilityException.class,
                () -> Requests.decide(List.of(DecideRequest.of("", "", List.of())), c -> {
                    throw new UnsupportedCapabilityException("m", c, Set.of());
                })).asked(), "the trait first, before the request");
    }

    @Test
    void thePromptIsTheSystemThenTheInstructionAndTheLabelsAndTheInputAsTheUsers() {
        assertEquals("Classify the issue.\n\nAnswer with exactly one of: bug, feature, question.",
                Decisions.system(null, "Classify the issue.", LABELS));
        assertEquals("You triage issues.\n\nClassify the issue.\n\nAnswer with exactly one of: bug, feature, question.",
                Decisions.system("You triage issues.", "Classify the issue.", LABELS));
        assertEquals(Map.of("role", "user", "content", "The app crashes."), Decisions.user("The app crashes.", List.of()));
        Image image = png(2, 2);
        String url = Decisions.dataUrl(image);
        assertEquals("data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(image.png()), url);
        assertEquals(Map.of("role", "user", "content", List.of(
                        Map.of("type", "image_url", "image_url", Map.of("url", url)), Map.of("type", "text", "text", "Look."))),
                Decisions.user("Look.", List.of(url)), "the images before the text, as a chat's");

        var req = Decisions.engineRequest(List.of(OK.withSystem("S"), DecideRequest.of(OK.instruction(), "Add dark mode.", LABELS)
                .withSystem("S").withImage(image)));
        assertEquals(List.of("requests", "labels", "shared_messages"), List.copyOf(req.keySet()));
        assertEquals(LABELS, req.get("labels"));
        assertEquals(1, req.get("shared_messages"), "the system message is kept from one input to the next");
        Map<String, Object> system = Map.of("role", "system", "content", Decisions.system("S", OK.instruction(), LABELS));
        assertEquals(List.of(Map.of("messages", List.of(system, Decisions.user("The app crashes.", List.of()))),
                Map.of("messages", List.of(system, Decisions.user("Add dark mode.", List.of(url))))), req.get("requests"));
        assertDoesNotThrow(() -> Json.parse(Json.write(req)));
    }

    @Test
    void consecutiveRequestsWithOneQuestionAreOneRun() {
        DecideRequest a = OK, b = DecideRequest.of(OK.instruction(), "Add dark mode.", LABELS);
        DecideRequest otherLabels = DecideRequest.of(OK.instruction(), "x", List.of("yes", "no"));
        DecideRequest otherInstruction = DecideRequest.of("Is it urgent?", "x", LABELS);
        DecideRequest withSystem = b.withSystem("S");
        assertEquals(List.of(List.of(a, b)), Decisions.runs(List.of(a, b)));
        assertEquals(List.of(List.of(a), List.of(otherLabels), List.of(b)), Decisions.runs(List.of(a, otherLabels, b)),
                "not gathered out of order: each run keeps its place");
        assertEquals(List.of(List.of(a), List.of(otherInstruction)), Decisions.runs(List.of(a, otherInstruction)));
        DecideRequest withImage = withSystem.withImage(png(1, 1));
        assertEquals(List.of(List.of(a), List.of(withSystem, withImage)), Decisions.runs(List.of(a, withSystem, withImage)),
                "images don't split a run");
        assertEquals(List.of(List.of(a), List.of(DecideRequest.of(a.instruction(), "y", List.of("question", "feature", "bug")))),
                Decisions.runs(List.of(a, DecideRequest.of(a.instruction(), "y", List.of("question", "feature", "bug")))),
                "labels in another order are another question");
        assertEquals(List.of(), Decisions.runs(List.of()));
    }

    @Test
    void probabilitiesAreTheLabelsSharesOfTheirProbability() {
        Decision d = Decisions.decision(LABELS, new double[] {Math.log(0.6), Math.log(0.2), Math.log(0.1)}, 42);
        assertEquals(List.of("bug", "feature", "question"), d.labels().stream().map(LabelScore::label).toList());
        assertEquals(0.6 / 0.9, d.labels().get(0).probability(), 1e-12);
        assertEquals(0.2 / 0.9, d.labels().get(1).probability(), 1e-12);
        assertEquals(0.1 / 0.9, d.labels().get(2).probability(), 1e-12);
        assertEquals(Math.log(0.2), d.labels().get(1).logprob(), 1e-12, "the logprob as the engine gave it");
        assertEquals(0.9, d.coverage(), 1e-12);
        assertEquals("bug", d.best().label());
        assertEquals(42, d.promptTokens());

        // labels the model all but ruled out still share 1: worked out from the largest down, not exp(-1000) / 0
        Decision far = Decisions.decision(List.of("a", "b", "c"), new double[] {-1000, -1001, -2000}, 1);
        double sum = far.labels().stream().mapToDouble(LabelScore::probability).sum();
        assertEquals(1, sum, 1e-12);
        assertEquals(1 / (1 + Math.exp(-1)), far.labels().get(0).probability(), 1e-12);
        assertEquals(0, far.coverage());
        assertEquals(0, far.labels().get(2).probability(), 1e-300);

        Decision tie = Decisions.decision(List.of("x", "y"), new double[] {-1, -1}, 0);
        assertEquals("x", tie.best().label(), "of labels as likely, the first");
        assertEquals(0.5, tie.labels().get(1).probability());

        // rounding just above 0 is a probability of 1; past that, or not finite, no probability has it
        assertEquals(0, Decisions.decision(List.of("x", "y"), new double[] {1e-9, -50}, 0).labels().get(0).logprob());
        for (double bad : new double[] {0.5, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY})
            assertThrows(IllegalStateException.class, () -> Decisions.decision(List.of("x", "y"), new double[] {bad, -1}, 0), "" + bad);
    }

    @Test
    void theEnginesReplyIsADecisionForEachRequestOrTheEnginesFault() {
        String reply = "{\"decisions\":[{\"labels\":[{\"logprob\":-0.1},{\"logprob\":-3},{\"logprob\":-5}],\"prompt_tokens\":30},"
                + "{\"labels\":[{\"logprob\":-4},{\"logprob\":-0.2},{\"logprob\":-6}],\"prompt_tokens\":31}],"
                + "\"usage\":{\"prompt_tokens\":45,\"label_tokens\":12},\"ends_with_turn_end\":true}";
        List<Decision> ds = Decisions.decisions(Json.parse(reply), LABELS, 2);
        assertEquals(List.of("bug", "feature"), ds.stream().map(d -> d.best().label()).toList());
        assertEquals(List.of(30, 31), ds.stream().map(Decision::promptTokens).toList());
        assertArrayEquals(new int[] {45, 12}, Decisions.usage(Json.parse(reply)));
        String one = "{\"labels\":[{\"logprob\":-1},{\"logprob\":-2},{\"logprob\":-3}]}";
        for (String bad : List.of("{}", "[]", "{\"decisions\":5}", "{\"decisions\":[]}",
                "{\"decisions\":[" + one + "]}",   // one decision for two requests
                "{\"decisions\":[" + one + ",{\"labels\":[{\"logprob\":-1},{\"logprob\":-1}]}]}",   // two labels of three
                "{\"decisions\":[" + one + ",{\"labels\":[{\"logprob\":-1},{\"logprob\":\"-1\"},{\"logprob\":-1}]}]}",
                "{\"decisions\":[" + one + ",{\"labels\":[{\"logprob\":-1},{\"logprob\":0.5},{\"logprob\":-1}]}]}"))
            assertThrows(IllegalStateException.class, () -> Decisions.decisions(Json.parse(bad), LABELS, 2), bad);
    }

    @Test
    void aDecisionHasAtLeastOneLabelAndKeepsItsOwnCopy() {
        assertThrows(IllegalArgumentException.class, () -> new Decision(List.of(), 0));
        List<LabelScore> scores = new ArrayList<>(List.of(new LabelScore("a", -1, 1)));
        Decision d = new Decision(scores, 0);
        scores.clear();
        assertEquals(1, d.labels().size(), "copied");
    }
}
