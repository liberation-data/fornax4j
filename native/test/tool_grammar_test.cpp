// The grammar a chat template's tool calls are held to, from llama.cpp's own chat code (common_chat_templates_apply),
// with no model: patch 0029 (#390, #391). parallel_tool_calls false allows one <tool_call> block, not several; a
// required call (tool_choice required, or a named tool, which a server sends as required with it alone) comes first,
// after any reasoning, with no text before it that could run on and never reach it. Auto's grammar is lazy, from
// the first call's marker, so the text before a call is free there, as it was. Patch 0030 (#603): with a response
// format, a required call is the reply, the schema kept for the answer after it; auto's reply is a call or the schema's
// answer, and either parses back, after reasoning too; none keeps the schema alone, as it was.
#include "chat.h"
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static std::string read(const char * path) {
    std::ifstream f(path);
    std::stringstream s;
    s << f.rdbuf();
    return s.str();
}

// The grammar rule named `name`, its right-hand side
static std::string rule(const std::string & grammar, const std::string & name) {
    auto at = grammar.find("\n" + name + " ::= ");
    if (at == std::string::npos && grammar.rfind(name + " ::= ", 0) == 0) at = (size_t) -1;
    else if (at == std::string::npos) return "";
    size_t start = at + 1 + name.size() + 5, end = grammar.find('\n', start);
    return grammar.substr(start, end == std::string::npos ? std::string::npos : end - start);
}

static common_chat_params apply(const common_chat_templates * t, common_chat_tool_choice choice, bool parallel,
                                const std::string & schema = "") {
    common_chat_templates_inputs in;
    common_chat_msg user;
    user.role = "user";
    user.content = "What is the weather in Oslo and Paris?";
    in.messages = {user};
    in.tools = {{"get_weather", "The weather in a city now", R"({"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]})"},
                {"get_time", "The local time in a city now", R"({"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]})"}};
    in.tool_choice = choice;
    in.parallel_tool_calls = parallel;
    in.json_schema = schema;
    in.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;   // as fornax_llama.cpp asks: thinking to reasoning_content
    return common_chat_templates_apply(t, in);
}

static std::string grammar(const common_chat_templates * t, common_chat_tool_choice choice, bool parallel,
                           const std::string & schema = "") {
    return apply(t, choice, parallel, schema).grammar;
}

static size_t count(const std::string & s, const std::string & what) {
    size_t n = 0;
    for (auto at = s.find(what); at != std::string::npos; at = s.find(what, at + 1)) n++;
    return n;
}

// A whole reply, parsed as the request's parser takes it
static common_chat_msg parse(const common_chat_params & params, const std::string & reply) {
    common_chat_parser_params pp(params);
    pp.parser = params.parser;
    return common_chat_parse(common_chat_input(reply), false, pp);
}

// tool_grammar <a template file, whose tool calls are a <tool_call> block each>
int main(int argc, char ** argv) {
    if (argc != 2) { printf("usage: tool_grammar <template.jinja>\n"); return 2; }
    auto t = common_chat_templates_init(nullptr, read(argv[1]), "<s>", "</s>");
    std::string many = grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_AUTO, true), one = grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_AUTO, false);
    CHECK(rule(many, "tool-calls").find(")+") != std::string::npos);   // several blocks, as before
    CHECK(rule(one, "tool-calls").find(")+") == std::string::npos);    // one block
    CHECK(rule(one, "tool-calls").find("tool-call") != std::string::npos);
    std::string required = grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_REQUIRED, true), root = rule(required, "root");
    CHECK(!root.empty());
    // after the reasoning's optional group, the calls themselves: no text (an until-) before them
    std::string after = root.substr(root.rfind(")?") == std::string::npos ? 0 : root.rfind(")?") + 2);
    CHECK(after.find("until-") == std::string::npos && after.find("tool-calls") != std::string::npos);

    const std::string schema = R"({"type": "object", "properties": {"answer": {"type": "string"}}, "required": ["answer"]})";
    std::string with_auto = rule(grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_AUTO, true, schema), "root"),
                with_required = rule(grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_REQUIRED, true, schema), "root"),
                with_none = rule(grammar(t.get(), COMMON_CHAT_TOOL_CHOICE_NONE, true, schema), "root");
    CHECK(with_auto.find("tool-calls") != std::string::npos && with_auto.find("response-format") != std::string::npos);
    // a call first, as a required one, or the schema's answer: no text (an until-) but each reasoning group's
    CHECK(count(with_auto, "until-") == count(with_auto, "\"<think>\""));
    CHECK(with_required.find("tool-calls") != std::string::npos && with_required.find("response-format") == std::string::npos);
    CHECK(with_none.find("tool-calls") == std::string::npos && with_none.find("response-format") != std::string::npos);
    // either of auto's replies parses, after reasoning too: the call as a call, the answer as content
    auto auto_params = apply(t.get(), COMMON_CHAT_TOOL_CHOICE_AUTO, true, schema);
    CHECK(!auto_params.grammar_lazy);
    const std::string call = R"(<tool_call>
{"name": "get_weather", "arguments": {"city": "Oslo"}}
</tool_call>)", answer = R"({"answer": "sunny"})";
    for (const std::string & think : {std::string(), std::string("<think>\nThe weather tool.\n</think>\n\n")}) {
        auto called = parse(auto_params, think + call), answered = parse(auto_params, think + answer);
        CHECK(called.tool_calls.size() == 1 && called.tool_calls[0].name == "get_weather" && called.content.empty());
        CHECK(answered.tool_calls.empty() && answered.content == answer);
        CHECK(think.empty() || (called.reasoning_content.rfind("The weather tool.", 0) == 0
                                && answered.reasoning_content.rfind("The weather tool.", 0) == 0));
    }
    printf("ok\n");
    return 0;
}
