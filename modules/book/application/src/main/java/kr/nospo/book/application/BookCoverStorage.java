package kr.nospo.book.application;

import java.util.UUID;

public interface BookCoverStorage {
    String upload(UUID bookId, byte[] png);
}
