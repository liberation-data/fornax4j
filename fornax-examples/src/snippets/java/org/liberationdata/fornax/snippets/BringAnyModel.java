package org.liberationdata.fornax.snippets;

// --8<-- [start:llama]
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Result;
// --8<-- [end:llama]
// --8<-- [start:api]
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Reply;
// --8<-- [end:api]
// --8<-- [start:llama]
// --8<-- [start:api]
import java.util.List;
// --8<-- [end:api]
// --8<-- [end:llama]

/** The snippets of website/src/content/docs/docs/guides/bring-any-model.md: compiled, never run. */
class BringAnyModel {
    void llama() {
        // --8<-- [start:llama]
        try (var llm = new LlamaModel("Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M")) {   // the reference fornax pull took
            Result r = llm.chat(List.of(LlamaModel.Message.user("Name three uses for a brick kiln. One line.")), Options.DEFAULT);
            System.out.println(r.text());
            System.out.println(r.promptTokens() + " prompt tokens, " + r.generatedTokens() + " generated");
        }
        // --8<-- [end:llama]
    }

    void api() {
        // --8<-- [start:api]
        try (Fornax fornax = Fornax.open()) {   // in-process, or on the Fornax4j Server that fornax.server names
            Chat chat = fornax.chat("Qwen/Qwen2.5-1.5B-Instruct-GGUF:Q4_K_M");
            Reply r = chat.chat(List.of(Message.user("What is a fornax? One sentence.")));
            System.out.println(r.text());
        }
        // --8<-- [end:api]
    }
}
