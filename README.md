# The One — Tiered-Cache Search Engine

Zero-dependency Java HTTP search engine with BM25 ranking, boolean OR/AND search, on-demand URL crawling, a byte-budgeted 2Q RAM cache, and Cloudflare R2 cold storage (with local `snapshots/` fallback).

- **Live UI:** https://royal-sun-df63.mohamedaadil-n.workers.dev
- **Backend:** Pure Java (`com.sun.net.httpserver.HttpServer`, no external JSON libraries)
- **Cold Storage:** Cloudflare R2 (`the-one-snapshots`)

## Quick Start

```bash
mkdir -p out
javac -d out $(find src -name "*.java")
java -cp out com.searchengine.Main

