package kr.nospo.book.application;

import java.util.UUID;
import kr.nospo.support.ApiException;
import org.springframework.stereotype.Service;

@Service
public class BookCoverService {
    private final BookStore books;
    private final BookCoverStorage storage;

    public BookCoverService(BookStore books, BookCoverStorage storage) {
        this.books = books;
        this.storage = storage;
    }

    public String replace(UUID bookId, byte[] png) {
        if (books.find(bookId).isEmpty()) throw notFound();
        String coverUrl = storage.upload(bookId, png);
        if (!books.updateCover(bookId, coverUrl)) throw notFound();
        return coverUrl;
    }

    private ApiException notFound() {
        return new ApiException(404, "RESOURCE_NOT_FOUND");
    }
}
