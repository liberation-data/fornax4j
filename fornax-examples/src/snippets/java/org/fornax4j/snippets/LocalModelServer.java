package org.fornax4j.snippets;

// --8<-- [start:langchain4j]
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
// --8<-- [end:langchain4j]

/** The snippets of website/src/content/docs/docs/guides/local-model-server.md: compiled, never run. */
class LocalModelServer {
    void langchain4j() {
        // --8<-- [start:langchain4j]
        var chat = OpenAiChatModel.builder()
                .baseUrl(System.getenv("FORNAX_URL") + "/v1")
                .apiKey(System.getenv("FORNAX_KEY"))
                .modelName("qwen3-4b")
                .build();
        System.out.println(chat.chat("Name three glazes for stoneware."));

        var embeddings = OpenAiEmbeddingModel.builder()
                .baseUrl(System.getenv("FORNAX_URL") + "/v1")
                .apiKey(System.getenv("FORNAX_KEY"))
                .modelName("bge-m3")
                .build();
        System.out.println(embeddings.embed("kiln").content().dimension());
        // --8<-- [end:langchain4j]
    }
}
