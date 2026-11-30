package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.MediaSegment;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.SearchResult;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Shared identity and ordering rules for asset- and segment-level candidates. */
final class SearchResultAggregation {
    private SearchResultAggregation() {
    }

    static void add(Map<String, SearchResult> results, Asset asset,
                    Optional<MediaSegment> segment, double score,
                    ResultGranularity granularity) {
        SearchResult candidate = granularity == ResultGranularity.SEGMENT && segment.isPresent()
                ? new SearchResult(asset, segment.orElseThrow(), score)
                : new SearchResult(asset, score);
        results.merge(candidate.hitId(), candidate,
                (left, right) -> left.score() >= right.score() ? left : right);
    }

    static List<SearchResult> ranked(Map<String, SearchResult> results) {
        return results.values().stream()
                .sorted(Comparator.comparingDouble(SearchResult::score).reversed()
                        .thenComparing(result -> result.asset().id())
                        .thenComparing(SearchResult::hitId))
                .toList();
    }

    static String fusionKey(SearchResult result, ResultGranularity granularity) {
        return granularity == ResultGranularity.SEGMENT ? result.hitId() : "asset:" + result.asset().id();
    }
}
