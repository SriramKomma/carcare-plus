package ca.carcareplus.crawler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import ca.carcareplus.crawler.LiveContactCheck.Outcome;
import ca.carcareplus.crawler.LiveContactCheck.Planned;
import ca.carcareplus.exceptions.InvalidInputException;
import ca.carcareplus.models.ServiceDocument;

/** Live scraping during a search, with a fake fetcher: no internet, no waiting. All sites are invented. */
class LiveContactCheckTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T15:00:00Z"), ZoneOffset.UTC);

    private static ServiceDocument shop(String id, String title, String website) {
        ServiceDocument doc = new ServiceDocument("https://www.openstreetmap.org/node/" + id, "OpenStreetMap");
        doc.setTitle(title);
        doc.setWebsite(website);
        return doc;
    }

    private static String url(String id) {
        return "https://www.openstreetmap.org/node/" + id;
    }

    // ------------------------------------------------------------- plan

    @Test
    void onlyOurOwnShopsWithTheirOwnWebsiteAreVisited() {
        List<ServiceDocument> docs = List.of(
                shop("1", "Joe's Auto", "www.joesauto.example"),
                shop("2", "Facebook Garage", "https://facebook.com/garage"),
                shop("3", "Muffler Branch A", "https://chain.example"),
                shop("4", "Muffler Branch B", "https://chain.example/b"),
                shop("5", "No Website Tires", null));

        List<Planned> plan = LiveContactCheck.plan(docs,
                List.of(url("1"), url("2"), url("3"), url("5"), "https://evil.example/", url("1")));

        assertEquals(List.of(url("1"), url("2"), url("3")), plan.stream().map(Planned::shopUrl).toList(),
                "unknown URLs, shops without a website and repeats are left out");
        assertTrue(plan.get(0).visits());
        assertEquals("https://www.joesauto.example/", plan.get(0).website(), "https:// added like the saved contacts");
        assertTrue(plan.get(1).skipReason().contains("social media"));
        assertTrue(plan.get(2).skipReason().contains("2 shops"), "a chain's site is not this branch's");
    }

    @Test
    void atMostFiveWebsitesPerSearch() {
        List<ServiceDocument> docs = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            docs.add(shop(String.valueOf(i), "Shop " + i, "https://shop" + i + ".example"));
            urls.add(url(String.valueOf(i)));
        }
        List<Planned> plan = LiveContactCheck.plan(docs, urls);
        assertEquals(LiveContactCheck.MAX_SHOPS, plan.size());
        assertEquals(url("1"), plan.get(0).shopUrl(), "in the order of the results");
    }

    // ------------------------------------------------------------- run

    @Test
    void reportsEveryStepAndOnlyNewDetailsAreMarkedNew() throws InterruptedException {
        ServiceDocument joe = shop("1", "Joe's Auto", "https://joesauto.example");
        joe.setPhones(List.of("(519) 555-0100"));
        ServiceDocument blocked = shop("2", "Blocked Motors", "https://blocked.example");
        FakePageFetcher fetcher = new FakePageFetcher()
                .html("https://joesauto.example/", "<p>Call 519-555-0100</p><a href='/contact'>Contact</a>")
                .html("https://joesauto.example/contact", "<p>Service desk 519-555-0142</p><a href='mailto:joe@joesauto.example'>mail</a>")
                .html("https://blocked.example/robots.txt", "User-agent: *\nDisallow: /\n");
        LiveContactCheck check = new LiveContactCheck(new ContactScraper(fetcher, millis -> { }, CLOCK));

        Map<String, List<String>> steps = new ConcurrentHashMap<>();
        Map<String, Outcome> outcomes = new ConcurrentHashMap<>();
        List<String> pagesShown = Collections.synchronizedList(new ArrayList<>());
        check.run(LiveContactCheck.plan(List.of(joe, blocked), List.of(joe.getUrl(), blocked.getUrl())),
                new LiveContactCheck.Listener() {
                    @Override
                    public void step(Planned shop, String text) {
                        steps.computeIfAbsent(shop.shopUrl(), k -> Collections.synchronizedList(new ArrayList<>())).add(text);
                    }

                    @Override
                    public void page(Planned shop, String pageUrl, String html) {
                        pagesShown.add(pageUrl);
                    }

                    @Override
                    public void finished(Planned shop, Outcome outcome) {
                        outcomes.put(shop.shopUrl(), outcome);
                    }
                });

        Outcome joes = outcomes.get(joe.getUrl());
        assertTrue(joes.found());
        assertEquals(List.of("(519) 555-0100", "(519) 555-0142"), joes.phones(), "known first, then the new one");
        assertEquals(List.of("(519) 555-0142"), joes.newPhones());
        assertEquals(List.of("joe@joesauto.example"), joes.newEmails());
        assertEquals("https://joesauto.example/contact", joes.sourcePage());
        List<String> joeSteps = steps.get(joe.getUrl());
        assertTrue(joeSteps.get(0).startsWith("Reading https://joesauto.example/robots.txt"));
        assertTrue(joeSteps.stream().anyMatch(s -> s.startsWith("Downloading the contact page")));

        assertEquals(List.of("https://joesauto.example/", "https://joesauto.example/contact"), pagesShown,
                "every downloaded page is handed on, so the web page can show it; robots.txt is not a page");

        Outcome blockedOutcome = outcomes.get(blocked.getUrl());
        assertFalse(blockedOutcome.found());
        assertEquals("robots.txt does not allow it", blockedOutcome.note());
        assertEquals(List.of("https://blocked.example/robots.txt"),
                fetcher.requested().stream().filter(u -> u.contains("blocked")).toList(), "nothing but robots.txt");
    }

    @Test
    void aListenerThatFailsStopsTheCheck() {
        ServiceDocument joe = shop("1", "Joe's Auto", "https://joesauto.example");
        LiveContactCheck check = new LiveContactCheck(new ContactScraper(new FakePageFetcher(), millis -> { }, CLOCK));
        List<Planned> plan = LiveContactCheck.plan(List.of(joe), List.of(joe.getUrl()));
        IllegalStateException problem = assertThrows(IllegalStateException.class, () -> check.run(plan,
                new LiveContactCheck.Listener() {
                    @Override
                    public void step(Planned shop, String text) {
                        throw new IllegalStateException("browser went away");
                    }

                    @Override
                    public void finished(Planned shop, Outcome outcome) {
                    }
                }));
        assertEquals("browser went away", problem.getMessage());
    }

    @Test
    void needsAScraper() {
        assertThrows(InvalidInputException.class, () -> new LiveContactCheck(null));
    }
}
