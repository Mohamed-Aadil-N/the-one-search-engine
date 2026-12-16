package com.searchengine.index;

import java.util.*;
public class Tokenizer{
    private static final Set<String> STOP_WORDS = Set.of(
    "a", "an", "and", "are", "as", "at", "be", "by",
    "for", "from", "in", "is", "it", "of", "on", "or",
    "that", "the", "to", "was", "were", "with");

    public List<String> tokenize(String text){
        List<String> tokens = new ArrayList<>();
        if(text == null || text.isBlank()) return tokens;
        else{
            String[] parts = text.toLowerCase().split("[^a-z0-9^]+");
            for(String part : parts){
                if(part.length() > 1 && (!STOP_WORDS.contains(part))){
                    tokens.add(part);
                }
            }
        }
        return tokens;
    }
}