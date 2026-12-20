package com.searchengine.index;

import com.searchengine.model.*;
import java.util.*;

public class InvertedIndex{
    private final Map<String,List<Posting>> index = new HashMap<>();
    private final Map<Integer,Document> documents = new HashMap<>();
    private final Tokenizer tokenizer = new Tokenizer();

    public void addDocument(int docId, String title, String sourcePath, String content){
        List<String> tokens = tokenizer.tokenize(content);
        Map<String,Integer> termFreq = new HashMap<>();
        for(String token : tokens){
            termFreq.put(token,termFreq.getOrDefault(token,0)+1);
        }
        documents.put(docId,new Document(docId, title, sourcePath, tokens.size(), content));

        for(Map.Entry<String,Integer> entry:termFreq.entrySet()){
            index.computeIfAbsent(entry.getKey(), k -> new ArrayList<>()).add(new Posting(docId, entry.getValue()));
        }
    }
    public List<Posting> getPostings(String term){
        if(term == null) return List.of();
        return index.getOrDefault(term.toLowerCase(),List.of());
    }
    public Document getDocument(int docId){
        return documents.get(docId);
    }
    public Set<Integer> searchOr(String query){
        Set<Integer> results = new LinkedHashSet<>();
        List<String> tokens = tokenizer.tokenize(query);
        for(String token : tokens){
            for(Posting posting:getPostings(token)){
                results.add(posting.getDocId());
            }
        }
        return results;
    }
    public Set<Integer> searchAnd(String query) {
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
    public int getDocumentCount() {
    return documents.size();
    }
}