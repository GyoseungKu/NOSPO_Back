package kr.nospo.book.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.util.List;
import kr.nospo.book.application.BookCoverService;
import kr.nospo.member.application.ProfileImageCodec;
import kr.nospo.support.ApiException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@Tag(name = "도서")
public class AdminBookCoverController {
    public static final String PATH = "/api/v1/admin/books/{bookId}/cover";
    private static final long MAX_FILE_BYTES = 5L * 1024 * 1024;

    private final BookCoverService covers;
    private final ProfileImageCodec images;

    public AdminBookCoverController(BookCoverService covers, ProfileImageCodec images) {
        this.covers = covers;
        this.images = images;
    }

    @PutMapping(path = PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "도서·웹소설 표지 업로드",
            security = @SecurityRequirement(name = "bearerAuth"),
            description = "관리자가 등록된 도서의 표지를 R2에 올리고 공개 URL을 저장합니다. "
                    + "image 파트는 최대 5 MiB의 정적 JPEG, PNG 또는 WebP입니다.",
            responses = {
                @ApiResponse(responseCode = "200", description = "저장된 표지 URL", useReturnTypeSchema = true),
                @ApiResponse(responseCode = "400", description = "잘못된 도서 ID 또는 이미지 파트 누락"),
                @ApiResponse(responseCode = "401", description = "인증 필요"),
                @ApiResponse(responseCode = "403", description = "관리자 권한 필요"),
                @ApiResponse(responseCode = "404", description = "등록된 도서 없음"),
                @ApiResponse(responseCode = "413", description = "이미지 크기 한도 초과"),
                @ApiResponse(responseCode = "422", description = "지원하지 않거나 손상된 이미지"),
                @ApiResponse(responseCode = "503", description = "COVER_STORAGE_UNAVAILABLE")
            })
    public kr.nospo.support.ApiResponse<CoverResponse> upload(
            @PathVariable String bookId, @RequestPart("image") List<MultipartFile> files) {
        var id = BookRequest.id(bookId);
        if (files.size() != 1) throw new ApiException(400, "INVALID_REQUEST", "image", "SINGLE_FILE_REQUIRED");
        var image = files.getFirst();
        if (image.isEmpty()) throw new ApiException(422, "INVALID_IMAGE", "image", "EMPTY");
        if (image.getSize() > MAX_FILE_BYTES) throw new ApiException(413, "IMAGE_TOO_LARGE");
        byte[] png;
        try {
            png = images.sanitize(image.getBytes());
        } catch (IOException unreadable) {
            throw new ApiException(422, "INVALID_IMAGE", "image", "UNREADABLE");
        }
        return kr.nospo.support.ApiResponse.of(new CoverResponse(covers.replace(id, png)));
    }

    public record CoverResponse(String coverUrl) {}
}
