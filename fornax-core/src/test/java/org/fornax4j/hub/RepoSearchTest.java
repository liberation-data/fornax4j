package org.fornax4j.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@link RepoIndex#derived}: the repos the Hub lists as made from a model, for finding a set's fine-tunes (#931). */
class RepoSearchTest {
    final FakeHub hub = newHub();

    static FakeHub newHub() {
        try { return new FakeHub(); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    @AfterEach void close() { hub.close(); }

    RepoIndex index() { return new RepoIndex(hub.endpoint(), null); }

    @Test void asksTheHubForWhatNamesTheModelMostDownloadedFirstAndKeepsWhatItSaysOfEach() throws IOException {
        hub.searchAnswer = """
            [{"id":"acme/tune","downloads":120,"likes":7,"gated":"manual","cardData":{"license":"other","license_name":"acme-licence"},
              "tags":["base_model:finetune:Base/Model","base_model:Base/Model"]},
             {"id":"acme/lora","downloads":40,"likes":2,"gated":false,"cardData":{"license":"mit"},"tags":["base_model:adapter:base/model"]},
             {"id":"acme/both","downloads":3,"gated":false,"tags":["base_model:adapter:Base/Model","base_model:quantized:Base/Model"]},
             {"id":"no slash"},{"downloads":5},"text"]""";
        List<RepoIndex.Derived> found = index().derived("Base/Model", " ltx tune ", 10);
        assertEquals(List.of(
                new RepoIndex.Derived("acme/tune", 120, 7, true, "acme-licence", false),
                new RepoIndex.Derived("acme/lora", 40, 2, false, "mit", true),
                new RepoIndex.Derived("acme/both", 3, 0, false, null, false)), found);
        String q = hub.searches.get(0);
        assertTrue(q.contains("filter=base_model:Base/Model"), q);
        assertTrue(q.contains("search=ltx tune"), q);
        assertTrue(q.contains("sort=downloads&direction=-1&limit=10"), q);
        assertTrue(q.contains("expand[]=gated") && q.contains("expand[]=cardData") && q.contains("expand[]=tags"), q);
    }

    @Test void asksForNoSearchWhenNoneIsGivenAndHoldsTheLimitToTheMost() throws IOException {
        index().derived("Base/Model", "  ", 100_000);
        index().derived("Base/Model", null, 0);
        assertFalse(hub.searches.get(0).contains("search="), hub.searches.get(0));
        assertTrue(hub.searches.get(0).contains("limit=" + RepoIndex.MAX_DERIVED), hub.searches.get(0));
        assertTrue(hub.searches.get(1).contains("limit=1&"), hub.searches.get(1));
    }

    @Test void keepsNoMoreThanTheLimitWhateverTheHubSends() throws IOException {
        hub.searchAnswer = "[{\"id\":\"a/a\"},{\"id\":\"b/b\"},{\"id\":\"c/c\"}]";
        assertEquals(List.of("a/a", "b/b"), index().derived("Base/Model", null, 2).stream().map(RepoIndex.Derived::repo).toList());
    }

    @Test void offlineItAsksNothing() {
        var e = assertThrows(HubException.class, () -> new RepoIndex(hub.endpoint(), null, true).derived("Base/Model", null, 5));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
        assertTrue(hub.searches.isEmpty());
    }

    @Test void aRefusalOrAnAnswerThatIsNoListIsSaid() {
        hub.searchStatus = 429;
        assertEquals(HubException.Reason.RATE_LIMITED, assertThrows(HubException.class, () -> index().derived("Base/Model", null, 5)).reason());
        hub.searchStatus = 200;
        hub.searchAnswer = "{\"error\":\"no\"}";
        assertEquals(HubException.Reason.PROTOCOL, assertThrows(HubException.class, () -> index().derived("Base/Model", null, 5)).reason());
    }

    @Test void sendsTheTokenAndSaysARefusedOneIsTheTokensNotARepos() throws IOException {
        new RepoIndex(hub.endpoint(), hub.token).derived("Base/Model", null, 5);
        index().derived("Base/Model", null, 5);
        assertEquals(List.of("Bearer " + hub.token, "null"), hub.searchAuth);
        hub.searchStatus = 401;
        var e = assertThrows(HubException.class, () -> new RepoIndex(hub.endpoint(), "hf_old").derived("Base/Model", null, 5));
        assertEquals(HubException.Reason.ACCESS_DENIED, e.reason());
        assertTrue(e.getMessage().contains("token") && !e.getMessage().contains("terms"), e.getMessage());
    }

    @Test void aSearchRefusedWithNoTokenSentAsksForOneNotForTermsToBeAccepted() {
        hub.searchStatus = 401;
        var e = assertThrows(HubException.class, () -> index().derived("Base/Model", null, 5));
        assertEquals(HubException.Reason.ACCESS_DENIED, e.reason());
        assertTrue(e.getMessage().contains("HF_TOKEN") && !e.getMessage().contains("terms"), e.getMessage());
    }

    @Test void aSearchsCharactersAreEncodedSoNoneEndsOrSplitsTheQuery() throws IOException {
        index().derived("Base/Model", "a&limit=1 #x+y", 10);
        String q = hub.searches.get(0);
        assertTrue(q.contains("search=a&limit=1 #x+y&sort=downloads&direction=-1&limit=10&"), q);
    }
}
