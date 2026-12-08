// The grammar a chat template's tool calls are held to, from llama.cpp's own chat code (common_chat_templates_apply),
// with no model: patch 0029 (#390, #391). parallel_tool_calls false allows one <tool_call> block, not several; a
// required call (tool_choice required, or a named tool, which a server sends as required with it alone) comes first,
// after any reasoning, with no text before it that could run on and never reach it. Auto's grammar is lazy, from
// the first call's marker, so the text before a call is free there, as it was. Patch 0030 (#603): with a response
// format, a required call is the reply, the schema kept for the answer after it; auto's reply is a call or the schema's
// answer; none keeps the schema alone, as it was.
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

static std::string grammar(const common_chat_templates * t, common_chat_tool_choice choice, bool parallel,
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
    return common_chat_templates_apply(t, in).grammar;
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
    CHECK(with_auto.find("until-") == std::string::npos);   // a call first, as a required one, or the schema's answer
    CHECK(with_required.find("tool-calls") != std::string::npos && with_required.find("response-format") == std::string::npos);
    CHECK(with_none.find("tool-calls") == std::string::npos && with_none.find("response-format") != std::string::npos);
    printf("ok\n");
    return 0;
}
