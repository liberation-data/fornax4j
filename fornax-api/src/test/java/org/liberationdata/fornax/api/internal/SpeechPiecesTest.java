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
        String early = "Well, good day, I hope that the booking for this afternoon is still there.";
        assertEquals(List.of(early), SpeechPieces.of(" \n \n" + early),
                "15 characters are counted from its first word, not from blank lines before it");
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

    /**
     * Whatever the text, every character but whitespace lands in exactly one piece, in order, and none is blank. And
     * the early cut: half the texts are a first sentence the test builds (after punctuation alone, blank lines or
     * neither, and opening with a quote or not), with clause marks at random places and numbers that have marks in
     * them, then random text; the first piece with words in it ends at the first clause more than
     * {@link SpeechPieces#FIRST_CLAUSE_AFTER} characters into that sentence if the sentence is over
     * {@link SpeechPieces#LONG_FIRST_SENTENCE}, else it has the whole sentence. Checked against {@link #firstClause},
     * written here from the rule, not from the splitter's own code.
     */
    @Test
    void thePiecesAreTheTextCut() {
        String alphabet = "ab cd.!?…,;:\n\"')”。！？，3 e.g. Mr";
        String[] before = {"", "", "... ", "?! ", "…\n", "\n\n", " \n \n", "...\n\n  ", "  "};
        String[] openers = {"", "", "\"", "“", "(", "— "};
        String[] marks = {", ", "; ", ": ", ",\n", "，", "；", "："};
        String[] numbers = {"3,000", "10:30", "1,5", "a:b", "x;y"};
        String[] stops = {".", "!", "?", "…", "。", ""};
        Random r = new Random(11);
        for (int i = 0; i < 5000; i++) {
            var b = new StringBuilder();
            String prefix = "", sentence = null;
            boolean rest = true;
            if (r.nextBoolean()) {
                prefix = before[r.nextInt(before.length)];
                var s = new StringBuilder(openers[r.nextInt(openers.length)]);
                for (int words = 2 + r.nextInt(20); words > 0; words--) {
                    if (r.nextInt(6) == 0) s.append(numbers[r.nextInt(numbers.length)]);
                    else for (int c = 1 + r.nextInt(8); c > 0; c--) s.append((char) ('a' + r.nextInt(26)));
                    int k = r.nextInt(10);
                    s.append(k < 2 ? marks[r.nextInt(marks.length)] : k == 2 ? "\n" : " ");
                }
                // a word last, so that a clause cut leaves words to speak, and not one that reads as an abbreviation
                String stop = stops[r.nextInt(stops.length)];
                sentence = s.append("today").append(stop).toString();
                b.append(prefix).append(sentence).append(r.nextBoolean() ? " " : "");
                rest = !stop.isEmpty();   // else what followed would be the same sentence
                if (rest) b.append(' ');
            }
            if (rest) {
                for (int n = r.nextInt(200); n > 0; n--) {
                    if (r.nextInt(8) == 0) b.append(r.nextBoolean() ? "e.g. " : "Mr. ");
                    else b.append(alphabet.charAt(r.nextInt(alphabet.length())));
                }
            }
            String text = b.toString();
            List<String> pieces = SpeechPieces.of(text);
            for (String p : pieces) {
                assertFalse(p.isBlank(), text);
                assertEquals(p.strip(), p, text);
            }
            assertEquals(text.replaceAll("\\s", ""), String.join("", pieces).replaceAll("\\s", ""), text);
            assertEquals(text.isBlank(), pieces.isEmpty(), text);
            if (sentence == null) continue;
            String first = pieces.stream().filter(p -> p.codePoints().anyMatch(Character::isLetterOrDigit)).findFirst().orElseThrow();
            int clause = firstClause(sentence);
            if (sentence.length() > SpeechPieces.LONG_FIRST_SENTENCE && clause >= 0)
                assertEquals((prefix + sentence.substring(0, clause + 1)).strip(), first, text);
            else assertTrue(first.startsWith((prefix + sentence).strip()), text);
        }
    }

    /**
     * Where the early cut ends a long first sentence: the index of its first clause mark ({@code ,} {@code ;} {@code :}
     * followed by whitespace, or {@code ，；：}) that ends a piece of more than {@link SpeechPieces#FIRST_CLAUSE_AFTER}
     * characters; -1 for none. The test's sentences end in a word, so a mark is never their last character.
     */
    private static int firstClause(String sentence) {
        for (int k = SpeechPieces.FIRST_CLAUSE_AFTER; k < sentence.length() - 1; k++) {
            char c = sentence.charAt(k);
            if ("，；：".indexOf(c) >= 0 || ",;:".indexOf(c) >= 0 && Character.isWhitespace(sentence.charAt(k + 1))) return k;
        }
        return -1;
    }
}
