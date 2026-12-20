package com.searchengine;

import com.searchengine.api.SearchServer;
import com.searchengine.crawler.PageCrawler;
import com.searchengine.crawler.UrlFrontier;
import com.searchengine.index.InvertedIndex;
import com.searchengine.model.Document;
import com.searchengine.query.QueryEngine;
import com.searchengine.query.SearchResult;


import java.io.IOException;
import java.nio.file.*;
import java.util.*;
public class Main {
    public static void main(String[] args) throws IOException {
        InvertedIndex index = new InvertedIndex();

        Path docsDir = Paths.get("sample-docs");
        List<Path> files = Files.list(docsDir)
                .filter(p -> p.toString().endsWith(".txt"))
                .sorted()
                .toList();

        int docId = 1;
        for (Path file : files) {
            String content = Files.readString(file);
            String title = file.getFileName().toString();
            index.addDocument(docId++, title, file.toString(), content);
        }

        System.out.println("Indexed " + (docId - 1) + " documents.");
        System.out.println("Postings for 'index': " + index.getPostings("index"));
        System.out.println("OR search ('index trie'): " + index.searchOr("index trie"));
        System.out.println("AND search ('index bm25'): " + index.searchAnd("index bm25"));

        for (int id : index.searchAnd("index bm25")) {
            Document doc = index.getDocument(id);
            System.out.println("Matched doc -> " + doc.getTitle() + " (length=" + doc.getLength() + ")");
        }
        QueryEngine queryEngine = new QueryEngine(index);
        System.out.println("\n--- Ranked OR Search ('index trie') ---");
        List<SearchResult> rankedOr = queryEngine.searchOr("index trie");
        for (int i = 0; i < rankedOr.size(); i++) {
            System.out.println((i + 1) + ". " + rankedOr.get(i));
        }

        UrlFrontier frontier = new UrlFrontier();
        PageCrawler crawler = new PageCrawler(frontier, index, 5, "https://example.com");
        int crawledPages = crawler.crawl("https://example.com");

        System.out.println("\nCrawled pages added: " + crawledPages + " (seen URLs: " + frontier.getSeenCount() + ")");
        List<SearchResult> webResults = queryEngine.searchOr("example domain");
        for (int i = 0; i < webResults.size(); i++) {
            System.out.println((i + 1) + ". " + webResults.get(i));
        }
        SearchServer server = new SearchServer(8080, index, queryEngine);
        server.start();

    }
}
