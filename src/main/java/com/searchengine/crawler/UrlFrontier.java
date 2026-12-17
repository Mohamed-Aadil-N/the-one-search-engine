package com.searchengine.crawler;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

public class UrlFrontier {
    private final Deque<String> queue = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();

    public boolean addUrl(String url){
        if (url == null) {
            return false;
        }
        String trimmedUrl = url.trim();
        if (trimmedUrl.isEmpty()) {
            return false;
        }
        if (!seen.add(trimmedUrl)) {
            return false;
        }
        queue.offer(trimmedUrl);
        return true;
    }
    public String nextUrl(){
        if(queue.peek() != null){
            return queue.poll();
        }
        return null;
    }
    public boolean isEmpty(){
        if(queue.isEmpty()) return true;
        return false;
    }
    public int getSeenCount(){
        return seen.size();
    }

}
