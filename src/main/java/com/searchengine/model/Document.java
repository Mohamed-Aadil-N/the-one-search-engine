package com.searchengine.model;
public class Document {
    private final int docId;
    private final String title;
    private final String sourcePath;
    private final int length;
    private final String content;
    
    public Document(int docId, String title, String sourcePath, int length, String content){
        this.docId = docId;
        this.title = title;
        this.sourcePath = sourcePath;
        this.length = length;
        this.content = content;
    }
    public int getDocId(){
        return docId;
    }
    public String getTitle(){
        return title;
    }
    public String getSourcePath(){
        return sourcePath;
    }
    public int getLength(){
        return length;
    }
    public String getContent(){
        return content;
    }
}
