package com.searchengine.index;

import com.searchengine.crawler.UrlNormalizer;
import com.searchengine.model.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public class InvertedIndex {
    private final Map<String, List<Posting>> index = new HashMap<>();
    private final Map<Integer, Document> documents = new HashMap<>();
    private final Set<String> indexedSources = new HashSet<>();
    private final AtomicInteger nextDocId = new AtomicInteger(1);
    private final Tokenizer tokenizer = new Tokenizer();

    public synchronized int allocateDocId() {
        int id;
        do {
            id = nextDocId.getAndIncrement();
        } while (documents.containsKey(id));
        return id;
    }

    public synchronized boolean containsSource(String sourcePath) {
        String key = canonicalSourceKey(sourcePath);
        return key != null && indexedSources.contains(key);
    }

    public synchronized Document getDocumentBySource(String sourcePath) {
        String key = canonicalSourceKey(sourcePath);
        if (key == null) return null;
        for (Document doc : documents.values()) {
            if (key.equals(canonicalSourceKey(doc.getSourcePath()))) {
                return doc;
            }
        }
        return null;
    }

    public synchronized boolean addDocumentIfAbsent(String title, String sourcePath, String content) {
        String canonical = UrlNormalizer.normalize(sourcePath);
        String key = canonical != null ? canonical : sourcePath;
        if (key != null && indexedSources.contains(key)) {
            return false;
        }
        int docId = allocateDocId();
        addDocumentInternal(docId, title, canonical != null ? canonical : sourcePath, content);
        if (key != null) {
            indexedSources.add(key);
        }
        return true;
    }

    public synchronized void addDocument(int docId, String title, String sourcePath, String content) {
        String canonical = UrlNormalizer.normalize(sourcePath);
        String key = canonical != null ? canonical : sourcePath;
        removePostingsForDoc(docId);
        addDocumentInternal(docId, title, key, content);
        if (key != null) {
            indexedSources.add(key);
        }
    }

    private void addDocumentInternal(int docId, String title, String sourcePath, String content) {
        List<String> tokens = tokenizer.tokenize(content);
        Map<String, Integer> termFreq = new HashMap<>();
        for (String token : tokens) {
            termFreq.put(token, termFreq.getOrDefault(token, 0) + 1);
        }
        documents.put(docId, new Document(docId, title, sourcePath, tokens.size(), content));

        for (Map.Entry<String, Integer> entry : termFreq.entrySet()) {
            index.computeIfAbsent(entry.getKey(), k -> new ArrayList<>())
                 .add(new Posting(docId, entry.getValue()));
        }
    }

    public synchronized List<Posting> getPostings(String term) {
        if (term == null) return List.of();
        return index.getOrDefault(term.toLowerCase(), List.of());
    }

    public synchronized Document getDocument(int docId) {
        return documents.get(docId);
    }

    public List<String> tokenize(String text) {
        return tokenizer.tokenize(text);
    }

    public synchronized Set<Integer> searchOr(String query) {
        Set<Integer> results = new LinkedHashSet<>();
        List<String> tokens = tokenizer.tokenize(query);
        for (String token : tokens) {
            for (Posting posting : getPostings(token)) {
                results.add(posting.getDocId());
            }
        }
        return results;
    }

    public synchronized Set<Integer> searchAnd(String query) {
        List<String> tokens = tokenizer.tokenize(query);
        if (tokens.isEmpty()) return new LinkedHashSet<>();
        List<Set<Integer>> docSets = new ArrayList<>();
        for (String token : tokens) {
            Set<Integer> docsForToken = new LinkedHashSet<>();
            for (Posting posting : getPostings(token)) {
                docsForToken.add(posting.getDocId());
            }
            docSets.add(docsForToken);
        }
        Set<Integer> results = new LinkedHashSet<>(docSets.get(0));
        for (int i = 1; i < docSets.size(); i++) {
            results.retainAll(docSets.get(i));
        }
        return results;
    }

    public synchronized int getDocumentCount() {
        return documents.size();
    }

    public synchronized Document evictDocument(int docId) {
        Document removed = documents.remove(docId);
        if (removed != null) {
            String key = canonicalSourceKey(removed.getSourcePath());
            if (key != null) {
                indexedSources.remove(key);
            }
        }
        removePostingsForDoc(docId);
        return removed;
    }

    private void removePostingsForDoc(int docId) {
        index.entrySet().removeIf(entry -> {
            List<Posting> postings = entry.getValue();
            postings.removeIf(p -> p.getDocId() == docId);
            return postings.isEmpty();
        });
    }

    private static String canonicalSourceKey(String sourcePath) {
        if (sourcePath == null) return null;
        String normalized = UrlNormalizer.normalize(sourcePath);
        return normalized != null ? normalized : sourcePath;
    }
}