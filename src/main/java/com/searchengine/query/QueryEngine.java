package com.searchengine.query;

import com.searchengine.index.InvertedIndex;
import com.searchengine.index.Tokenizer;
import com.searchengine.model.Document;
import com.searchengine.model.Posting;
import java.util.*;

public class QueryEngine {
    private static final double K1 = 1.5;
    private static final double B = 0.75;

    private final InvertedIndex index;
    private final Tokenizer tokenizer;

    public QueryEngine(InvertedIndex index) {
        this.index = index;
        this.tokenizer = new Tokenizer();
    }

    public List<SearchResult> searchOr(String query) {
        return rankQuery(query, false);
    }

    public List<SearchResult> searchAnd(String query) {
        return rankQuery(query, true);
    }

    private List<SearchResult> rankQuery(String query, boolean requireAllTerms) {
        List<String> tokens = tokenizer.tokenize(query);
        if (tokens.isEmpty()) {
            return List.of();
        }

        // Deduplicate query terms while preserving order
        Set<String> uniqueTerms = new LinkedHashSet<>(tokens);

        // Gather all indexed documents to compute total docs (N) and average length (avgDocLen)
        List<Document> allDocs = new ArrayList<>();
        int totalLength = 0;
        for (int docId = 1; ; docId++) {
            Document doc = index.getDocument(docId);
            if (doc == null) {
                break;
            }
            allDocs.add(doc);
            totalLength += doc.getLength();
        }

        if (allDocs.isEmpty()) {
            return List.of();
        }

        double totalDocs = allDocs.size();
        double avgDocLen = totalLength / totalDocs;

        Map<Integer, Double> scoresByDocId = new HashMap<>();
        Map<Integer, Integer> matchedTermsCount = new HashMap<>();

        for (String term : uniqueTerms) {
            List<Posting> postings = index.getPostings(term);
            if (postings.isEmpty()) {
                if (requireAllTerms) {
                    return List.of();
                }
                continue;
            }

            double df = postings.size();
            double idf = Math.log(1.0 + (totalDocs - df + 0.5) / (df + 0.5));

            for (Posting posting : postings) {
                int docId = posting.getDocId();
                Document doc = index.getDocument(docId);
                if (doc == null) {
                    continue;
                }

                double tf = posting.getTermFrequency();
                double docLen = Math.max(1, doc.getLength());
                double normLengthFactor = 1.0 - B + B * (docLen / avgDocLen);
                double tfComponent = (tf * (K1 + 1.0)) / (tf + K1 * normLengthFactor);
                double termScore = idf * tfComponent;

                scoresByDocId.merge(docId, termScore, Double::sum);
                matchedTermsCount.merge(docId, 1, Integer::sum);
            }
        }

        List<SearchResult> results = new ArrayList<>();
        int requiredCount = uniqueTerms.size();

        for (Map.Entry<Integer, Double> entry : scoresByDocId.entrySet()) {
            int docId = entry.getKey();
            if (requireAllTerms && matchedTermsCount.getOrDefault(docId, 0) < requiredCount) {
                continue;
            }
            Document doc = index.getDocument(docId);
            if (doc != null) {
                results.add(new SearchResult(doc, entry.getValue()));
            }
        }

        Collections.sort(results, (a, b) -> Double.compare(b.getScore(), a.getScore()));
        return results;
    }
}

