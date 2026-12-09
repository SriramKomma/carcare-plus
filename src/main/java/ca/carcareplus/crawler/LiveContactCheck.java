package ca.carcareplus.crawler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import ca.carcareplus.crawler.ContactScraper.Contact;
import ca.carcareplus.crawler.ContactScraper.Site;
import ca.carcareplus.exceptions.InvalidInputException;
import ca.carcareplus.models.ServiceDocument;

/**
 * Live scraping for one search: while the driver watches, visits the OWN websites
 * of a few shops in the search results and reports every step, so the web page
 * can show the scraping happen before it shows the results.
 *
 * The visit itself is ContactScraper's, with all its rules: robots.txt obeyed, at
 * least 3 s between requests to a site, at most the homepage and one contact page,
 * and only phone numbers and emails kept. Different shops are visited at the same
 * time (one thread each), which is still polite: every shop visited has its own
 * website, because a website shared by several shops (a chain) is skipped.
 *
 * Nothing is saved: the page shows what was found next to the results. The offline
 * "contacts" command is still the way to store details for later searches.
 */
public final class LiveContactCheck {

    /** At most this many websites per search, so the driver waits seconds, not minutes. */
    public static final int MAX_SHOPS = 5;
    /** At most this many shops may be named in one request. */
    public static final int MAX_REQUESTED = 20;

    /**
     * One shop named in the request.
     *
     * @param skipReason null if its website will be visited, else why not
     */
    public record Planned(String shopUrl, String title, String website,
                          List<String> knownPhones, List<String> knownEmails, String skipReason) {
        public Planned {
            knownPhones = knownPhones == null ? List.of() : List.copyOf(knownPhones);
            knownEmails = knownEmails == null ? List.of() : List.copyOf(knownEmails);
        }

        public boolean visits() {
            return skipReason == null;
        }
    }

    /**
     * What one visit gave.
     *
     * @param phones    known phones first, then the new ones worth showing
     * @param newPhones phones found on the website that CarCare+ did not have
     * @param note      why nothing was found ("" if something was)
     */
    public record Outcome(String shopUrl, boolean found, List<String> phones, List<String> emails,
                          List<String> newPhones, List<String> newEmails, String sourcePage, String note) {
    }

    /** Hears every step. Called from several threads at once: the listener must handle that. */
    public interface Listener {
        void step(Planned shop, String text);

        /** A page of the shop's website was downloaded (to show it while scraping). */
        default void page(Planned shop, String pageUrl, String html) {
        }

        void finished(Planned shop, Outcome outcome);
    }

    private final ContactScraper scraper;

    public LiveContactCheck(ContactScraper scraper) {
        if (scraper == null) {
            throw new InvalidInputException("LiveContactCheck needs a ContactScraper.");
        }
        this.scraper = scraper;
    }

    /**
     * Which of the named shops will be visited, in the order named. Only shops that
     * are in CarCare+'s own data can be named, so a request can never make the server
     * visit an address of its choosing. O(D + R) for D documents and R named shops.
     *
     * @param documents every document CarCare+ has
     * @param shopUrls  the shops (their CarCare+ URLs) from the search results
     */
    public static List<Planned> plan(List<ServiceDocument> documents, List<String> shopUrls) {
        Map<String, ServiceDocument> byUrl = new HashMap<>();
        Map<String, Integer> shopsPerHost = new HashMap<>();
        for (ServiceDocument doc : documents) {
            byUrl.put(doc.getUrl(), doc);
            String host = ContactScraper.ownSiteHost(doc.getWebsite());
            if (host != null) {
                shopsPerHost.merge(host, 1, Integer::sum);
            }
        }
        List<Planned> planned = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int visiting = 0;
        for (String url : shopUrls) {
            if (seen.size() >= MAX_REQUESTED || !seen.add(url)) {
                continue;
            }
            ServiceDocument doc = byUrl.get(url);
            if (doc == null || doc.getWebsite() == null || doc.getWebsite().isBlank()) {
                continue; // not one of our shops, or nothing to visit
            }
            String host = ContactScraper.ownSiteHost(doc.getWebsite());
            String reason = null;
            if (host == null) {
                reason = "social media or a directory, not the shop's own website";
            } else if (shopsPerHost.get(host) > 1) {
                reason = "website shared by " + shopsPerHost.get(host) + " shops (a chain), so it would not give this branch's number";
            } else if (visiting >= MAX_SHOPS) {
                continue; // enough for one search
            }
            if (reason == null) {
                visiting++;
            }
            planned.add(new Planned(doc.getUrl(), doc.getTitle(),
                    host == null ? doc.getWebsite() : ContactScraper.siteUrl(doc.getWebsite()),
                    doc.getPhones(), doc.getEmails(), reason));
        }
        return planned;
    }

    /**
     * Visits every planned shop (skipped ones are not visited), all at the same time,
     * and returns when all are done. If the listener throws (the browser went away),
     * the other visits are stopped and the exception is passed on.
     */
    public void run(List<Planned> planned, Listener listener) throws InterruptedException {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> visits = new ArrayList<>();
            for (Planned shop : planned) {
                if (!shop.visits()) {
                    continue;
                }
                visits.add(pool.submit(() -> {
                    Contact contact = scraper.scrape(new Site(shop.shopUrl(), shop.website()),
                            text -> listener.step(shop, text),
                            (pageUrl, html) -> listener.page(shop, pageUrl, html));
                    listener.finished(shop, outcomeFor(shop, contact));
                    return null;
                }));
            }
            for (Future<?> visit : visits) {
                try {
                    visit.get();
                } catch (ExecutionException e) {
                    visits.forEach(other -> other.cancel(true));
                    if (e.getCause() instanceof RuntimeException problem) {
                        throw problem;
                    }
                    throw new IllegalStateException(e.getCause());
                } catch (InterruptedException e) {
                    visits.forEach(other -> other.cancel(true));
                    throw e;
                }
            }
        }
    }

    /** Keeps only details worth showing (the same rules as the saved contacts) and marks the new ones. */
    static Outcome outcomeFor(Planned shop, Contact contact) {
        List<String> newPhones = new ArrayList<>(ContactScraper.forCustomers(contact.phones(), shop.knownPhones()));
        newPhones.removeAll(shop.knownPhones());
        List<String> newEmails = new ArrayList<>(ContactScraper.customerEmails(contact.emails()));
        newEmails.removeAll(shop.knownEmails());
        List<String> phones = new ArrayList<>(shop.knownPhones());
        phones.addAll(newPhones);
        List<String> emails = new ArrayList<>(shop.knownEmails());
        emails.addAll(newEmails);
        return new Outcome(shop.shopUrl(), contact.found(), phones, emails, newPhones, newEmails,
                contact.sourcePage(), contact.note());
    }
}
