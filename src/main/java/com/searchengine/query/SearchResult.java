package com.searchengine.query;

import com.searchengine.model.Document;

public class SearchResult {
    private final Document document;
    private final double score;

    public SearchResult(Document document, double score){
        this.document = document;
        this.score = score;
    }
    public Document getDocument(){
        return this.document;
    }
    public double getScore(){
        return score;
    }
    public int compareTo(SearchResult other){
        return Double.compare(other.score,this.score);
    }
    public String toString() {
        return String.format("%s (score=%.4f)", document.getTitle(), score);
    }
}
