package kr.nospo.book.application;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;

import kr.nospo.book.contract.Book;
import kr.nospo.book.contract.BookSummary;
import kr.nospo.book.contract.BookType;
import kr.nospo.book.contract.Page;
import kr.nospo.book.contract.SearchType;
import kr.nospo.book.contract.ShelfItem;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Supplies private shelf display data after the shelf transaction has returned. */
@Service
public class ShelfCoverPresentation {
    private static final String SOURCE = KakaoShelfStoragePolicy.SOURCE;
    private final BookStore books;
    private final TransientBookCatalog searchCache;
    private final ObjectProvider<BookSearchProvider> providers;
    private final BookSearchCache<String, Optional<String>> refreshed;
    private final Semaphore requests = new Semaphore(4);

    ShelfCoverPresentation(BookStore books, TransientBookCatalog searchCache,
                           ObjectProvider<BookSearchProvider> providers, Clock clock) {
        this.books = books;
        this.searchCache = searchCache;
        this.providers = providers;
        this.refreshed = new BookSearchCache<>(clock, Duration.ofMinutes(5), 1024);
    }

    public ShelfItem enrich(ShelfItem item) {
        return enrichItems(List.of(item)).getFirst();
    }

    public Page<ShelfItem> enrich(Page<ShelfItem> page) {
        return new Page<>(enrichItems(page.items()), page.nextCursor(), page.hasNext());
    }

    private List<ShelfItem> enrichItems(List<ShelfItem> items) {
        var missing = items.stream().map(ShelfItem::book)
                .filter(book -> book.bookType() == BookType.BOOK && book.coverUrl() == null)
                .map(BookSummary::bookId).toList();
        if (missing.isEmpty()) return items;
        var editions = books.findAll(missing).stream().collect(Collectors.toMap(Book::bookId, Function.identity()));
        // At most one cold provider lookup per HTTP response, including a shelf page with many books.
        var budget = new LookupBudget();
        return items.stream().map(item -> withCover(item, editions.get(item.book().bookId()), budget)).toList();
    }

    private ShelfItem withCover(ShelfItem item, Book edition, LookupBudget budget) {
        if (edition == null || !SOURCE.equals(edition.source())) return item;
        String isbn = BookIsbn.canonical(edition.isbn());
        if (isbn == null || !isbn.equals(edition.sourceItemId())) return item;
        var cached = searchCache.findBySource(SOURCE, isbn)
                .filter(book -> isbn.equals(BookIsbn.canonical(book.isbn())))
                .flatMap(book -> httpsCover(book.coverUrl()));
        if (cached.isEmpty()) {
            var recent = refreshed.get(isbn);
            cached = recent != null ? recent : refresh(isbn, budget);
        }
        return cached.map(url -> {
            var book = item.book();
            var summary = new BookSummary(book.bookId(), book.workId(), book.bookType(), book.title(), book.authors(),
                    book.publisher(), book.editionLabel(), book.isbn(), url);
            return new ShelfItem(summary, item.currentPosition(), item.highestPosition(), item.positionContext(),
                    item.progressPercent(), item.addedAt(), item.lastProgressAt());
        }).orElse(item);
    }

    private Optional<String> refresh(String isbn, LookupBudget budget) {
        if (budget.used) return Optional.empty();
        var provider = providers.stream().filter(p -> SOURCE.equals(p.source()) && p.transientResults())
                .findFirst().orElse(null);
        if (provider == null || !requests.tryAcquire()) return Optional.empty();
        budget.used = true;
        try {
            var result = provider.search(isbn, SearchType.ISBN, null, 5);
            var cover = result == null ? Optional.<String>empty() : result.items().stream()
                    .filter(book -> isbn.equals(book.sourceItemId()) && isbn.equals(BookIsbn.canonical(book.isbn())))
                    .map(book -> httpsCover(book.coverUrl())).flatMap(Optional::stream).findFirst();
            refreshed.put(isbn, cover);
            return cover;
        } catch (BookSearchProvider.Unavailable unavailable) {
            refreshed.put(isbn, Optional.empty());
            return Optional.empty();
        } finally {
            requests.release();
        }
    }

    private static Optional<String> httpsCover(String value) {
        if (value == null) return Optional.empty();
        try {
            var uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null)
                return Optional.of(value);
        } catch (IllegalArgumentException invalid) {
            // A malformed optional URL should not prevent reading the shelf.
        }
        return Optional.empty();
    }

    @Scheduled(fixedDelay = 60_000)
    void prune() { refreshed.prune(); }

    private static final class LookupBudget {
        private boolean used;
    }
}
