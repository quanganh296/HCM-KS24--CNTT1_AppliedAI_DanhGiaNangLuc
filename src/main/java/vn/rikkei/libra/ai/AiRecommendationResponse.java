package vn.rikkei.libra.ai;

import java.util.List;

public record AiRecommendationResponse(
        String query,
        List<RecommendedBookItem> items,
        String model) {

    public record RecommendedBookItem(
            Long bookId,
            String title,
            String author,
            String reason) {
    }
}

