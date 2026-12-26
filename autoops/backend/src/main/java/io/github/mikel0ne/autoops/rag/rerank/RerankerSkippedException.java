package io.github.mikel0ne.autoops.rag.rerank;

class RerankerSkippedException extends RuntimeException {

    RerankerSkippedException(String message) {
        super(message);
    }
}
