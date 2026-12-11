package org.liberationdata.fornax.api.internal;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class SpeechPiecesTest {

    @Test
    void sentencesArePieces() {
        assertEquals(List.of("Hello there.", "How are you?", "Fine!"), SpeechPieces.of("Hello there. How are you? Fine!"));
        assertEquals(List.of("Wait…", "what?!", "No."), SpeechPieces.of("  Wait… what?!\n\tNo.  "), "runs of stops, and the whitespace around each");
        assertEquals(List.of("One sentence with no stop"), SpeechPieces.of("One sentence with no stop"));
    }

    @Test
    void closingQuotesAndBracketsStayWithTheirSentence() {
        assertEquals(List.of("He said \"go.\"", "(Then he left.)", "She didn't."),
                SpeechPieces.of("He said \"go.\" (Then he left.) She didn't."));
    }

    @Test
    void cjkSentencesEndWithoutASpace() {
        assertEquals(List.of("你好。", "今天天气很好！", "你呢？"), SpeechPieces.of("你好。今天天气很好！你呢？"));
        assertEquals(List.of("こんにちは。", "元気ですか？"), SpeechPieces.of("こんにちは。元気ですか？"));
    }

    @Test
    void numbersAbbreviationsAndInitialsDontEndASentence() {
        assertEquals(List.of("It costs 3.5 dollars, e.g. at the shop.", "Done."),
                SpeechPieces.of("It costs 3.5 dollars, e.g. at the shop. Done."));
        assertEquals(List.of("Mr. Smith met Dr. Jones in the U.S. today.", "Hi."),
                SpeechPieces.of("Mr. Smith met Dr. Jones in the U.S. today. Hi."));
        assertEquals(List.of("J. R. R. Tolkien wrote it.", "Read it."), SpeechPieces.of("J. R. R. Tolkien wrote it. Read it."));
        assertEquals(List.of("See fornax4j.org for more."), SpeechPieces.of("See fornax4j.org for more."));
    }

    @Test
    void aBlankLineEndsAPieceButALineBreakDoesnt() {
        assertEquals(List.of("A heading", "Then the text\nwrapped over two lines."),
                SpeechPieces.of("A heading\n\nThen the text\nwrapped over two lines."));
        assertEquals(List.of("- one", "- two"), SpeechPieces.of("- one\n \n- two"));
    }

    /**
     * A first sentence over 60 characters is cut at its first clause at least 15 in, so the first piece comes quickly;
     * only the first is cut so.
     */
    @Test
    void aLongFirstSentenceIsCutAtAClause() {
        String first = "When the sun came up over the hills,";
        String rest = " the dogs began to bark, and the cows, slowly, walked out to the field.";
        String second = "Then, a long while later, after the farmer had eaten, and the dogs had slept, it rained.";
        assertEquals(List.of(first, rest.strip(), second), SpeechPieces.of(first + rest + " " + second));
        assertEquals(List.of("Short, and sweet.", "Yes."), SpeechPieces.of("Short, and sweet. Yes."), "a short sentence isn't cut");
        assertEquals(List.of("Thanks for calling, how can I help?"), SpeechPieces.of("Thanks for calling, how can I help?"),
                "nor one of 60 characters or fewer, though its clause is past 15");
        assertEquals(List.of("Well, yes, I think that the booking for this afternoon is still there,", "somewhere."),
                SpeechPieces.of("Well, yes, I think that the booking for this afternoon is still there, somewhere."),
                "a clause sooner than 15 characters in doesn't cut it: the next one does");
        assertEquals(List.of("a".repeat(70) + "，", "然后。"), SpeechPieces.of("a".repeat(70) + "，然后。"));
        assertEquals(List.of("x".repeat(70) + " at 10:30 and 3,000 more"), SpeechPieces.of("x".repeat(70) + " at 10:30 and 3,000 more"),
                "a clause mark inside a number isn't one");
        assertEquals(List.of("... " + first, rest.strip()), SpeechPieces.of("... " + first + rest),
                "the first sentence with words in it is the first, though punctuation alone comes before it");
    }

    @Test
    void aPieceOfOnlyPunctuationGoesWithItsNeighbour() {
        assertEquals(List.of("Hello. . ."), SpeechPieces.of("Hello. . ."));
        assertEquals(List.of("... Well then."), SpeechPieces.of("... Well then."));
        assertEquals(List.of("?!"), SpeechPieces.of("?!"), "no words at all: one piece, as it is");
        assertEquals(List.of("Hi!", "— Bye."), SpeechPieces.of("Hi! — Bye."));
    }

    @Test
    void blankTextHasNoPieces() {
        assertEquals(List.of(), SpeechPieces.of(""));
        assertEquals(List.of(), SpeechPieces.of(" \n\t "));
    }

    /** Whatever the text, every character but whitespace lands in exactly one piece, in order, and none is blank. */
    @Test
    void thePiecesAreTheTextCut() {
        String alphabet = "ab cd.!?…,;:\n\"')”。！？，3 e.g. Mr";
        Random r = new Random(11);
        for (int i = 0; i < 5000; i++) {
            var b = new StringBuilder();
            for (int n = r.nextInt(200); n > 0; n--) {
                if (r.nextInt(8) == 0) b.append(r.nextBoolean() ? "e.g. " : "Mr. ");
                else b.append(alphabet.charAt(r.nextInt(alphabet.length())));
            }
            String text = b.toString();
            List<String> pieces = SpeechPieces.of(text);
            for (String p : pieces) {
                assertFalse(p.isBlank(), text);
                assertEquals(p.strip(), p, text);
            }
            assertEquals(text.replaceAll("\\s", ""), String.join("", pieces).replaceAll("\\s", ""), text);
            assertEquals(text.isBlank(), pieces.isEmpty(), text);
        }
    }
}
