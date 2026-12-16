package com.searchengine.model;
public class Posting{
    private final int docId;
    private int termFrequency;
    public Posting(int docId , int termFrequency){
        this.docId = docId;
        this.termFrequency = termFrequency;
    }
    public int getDocId(){
        return docId;
    }
    public int getTermFrequency(){
        return termFrequency;
    }
    public void incrementFrequency(){
        this.termFrequency++;
    }
    public String toString(){
        return "(docId: "+docId+", termFrequency: "+termFrequency+")";
    }
}