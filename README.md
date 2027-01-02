# Mind the Dragons Hatchling for Java

[Mind the Dragons](https://mindthedragons.com) shows the owner of an MCP server how AI apps use its tools: which tools are called, how often a call is rejected or fails, which input was not valid, and which AI apps the calls come from.

The Hatchling is the part that runs on your server. It is one line in your code and has no dependencies.

- **It never slows or breaks a tool call.** It looks at each call after your server has answered, on a thread of its own.
- **It sends no input values and nothing a tool sent back**, unless you turn that on yourself.
- **With no key it does nothing.**

It is written in Java and works with every language on the JVM.

## Install

One package, `com.mindthedragons:mindthedragons`, for Java 17 or later.

With Maven:

```xml
<dependency>
  <groupId>com.mindthedragons</groupId>
  <artifactId>mindthedragons</artifactId>
  <version>0.2.1</version>
</dependency>
```

With Gradle:

```groovy
repositories { mavenCentral() }
dependencies { implementation "com.mindthedragons:mindthedragons:0.2.1" }
```

Your server's key comes from Mind the Dragons when you add your server. That is all the Hatchling needs: it knows the address to send to. Keep the key in a secret named `MINDTHEDRAGONS_KEY`. Never write it into your code.

## The one line

**A server behind a servlet**: Spring Boot and Spring MVC, Tomcat, Jetty, and every other servlet container (Jakarta Servlet 5 or later). `MindTheDragonsFilter` is a servlet filter. It works with any MCP server that a servlet serves, whichever package it is made with. Your server's own code does not change.

With Spring Boot, for example with Spring AI's MCP server starter for Spring MVC, the filter is one bean:

```java
import com.mindthedragons.MindTheDragonsFilter;
import com.mindthedragons.Options;

@Bean
MindTheDragonsFilter mindTheDragons() {
    return new MindTheDragonsFilter(new Options()
        .key(System.getenv("MINDTHEDRAGONS_KEY")));
}
```

With the official MCP package (`io.modelcontextprotocol.sdk:mcp`), whose web servers are servlets, add the filter where you add the servlet. On Tomcat:

```java
// "transport" is your HttpServletStreamableServerTransportProvider, HttpServletStatelessServerTransport or HttpServletMcpTransport.
context.addServletContainerInitializer((classes, servletContext) ->
    MindTheDragonsFilter.register(servletContext, new Options()
        .key(System.getenv("MINDTHEDRAGONS_KEY"))), null);
```

On Jetty:

```java
handler.addFilter(new FilterHolder(new MindTheDragonsFilter(new Options()
    .key(System.getenv("MINDTHEDRAGONS_KEY")))), "/*", EnumSet.of(DispatcherType.REQUEST));
```

In a `web.xml`, name the class `com.mindthedragons.MindTheDragonsFilter` and give it the init parameters `key` and `endpoint`.

Put the filter after your sign-in, and after response compression if you use it. Use it once, never twice: otherwise every call is recorded twice. If your container asks, the filter supports async requests.

**A server that is not reached over the web**, such as one that runs over standard input and output. One line before your MCP package starts puts the Hatchling in the place of `System.in` and `System.out`:

```java
import com.mindthedragons.MindTheDragons;
import com.mindthedragons.Options;

MindTheDragons.trackStdio(new Options()
    .key(System.getenv("MINDTHEDRAGONS_KEY")));

// The official MCP package, as before:
McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
    // ...
    .build();
```

If your MCP package takes the two streams from you, wrap them instead. The pair behaves exactly like the two you give it:

```java
MindTheDragons.Streams streams = MindTheDragons.trackStdio(System.in, System.out, options);
new StdioServerTransportProvider(McpJsonDefaults.getMapper(), streams.input(), streams.output());
```

**Anything else**, such as a server on Spring WebFlux, Quarkus, Micronaut or Ktor: see [The plain function](#the-plain-function).

## What it works out by itself

From each request and answer as they pass through:

1. Which tool was called, how long it took and how it ended.
2. The tool definitions, from your server's own answer to `tools/list`. You can also pass them in with `tools`.
3. For a rejected call, which input was not valid and why. Only the name of the input is sent, never its value or the server's message.
4. Whether a call started a long job and answered "still working". See [Long jobs](#long-jobs).
5. Which AI app made the call, when the app says so.

## How it adds no waiting

1. While your server reads the request and writes its answer, the Hatchling only keeps a copy of what goes by. The answer is passed on first.
2. Everything else happens afterwards, on a thread of the Hatchling's own: reading the request and the answer, working out the facts, and sending them.
3. Sending is tried twice, with 10 seconds for each try, and then given up. A batch that cannot be sent is dropped. A problem in the Hatchling never reaches your server, and an exception of your server passes through untouched.
4. When your program ends, the Hatchling sends what still waits in memory, for two seconds at most. On a platform that stops all work once an answer is out, call `MindTheDragons.flush(Duration.ofSeconds(5))` before your function returns. It waits until everything is sent, or until the time you give it is up.

## What it sends

1. **Tool call:** the time, the tool's name, a fingerprint of the tool's definition, how long the call took and how it ended. For a rejected call, the names of the inputs that were not valid with a reason for each. The reason comes from a fixed list: missing, wrong type, not an allowed value, wrong format, out of range, other.
2. **Sizes, not contents:** the size in bytes of what the agent sent and of what the tool sent back, whether the answer was empty, and how many items it held when that can be told.
3. **Which AI app:** the app's name when it says one, and two request headers, `User-Agent` and `X-Anthropic-Client`. No other header is ever sent.
4. **The chat a call belongs to**, when the AI app sends an ID for it. The ID is scrambled on your server first.
5. **Tool definition:** the tool's name, the fingerprint, and the names of its inputs and which are required. No descriptions.
6. **Your server's public name**, such as `https://mcp.acme.com/`, so that the server is known in the app. Never the path. It is only known when the request reached your server over https, or a proxy in front of it says so in `X-Forwarded-Proto`. `neverSendAddress` rules it out.
7. **Who a call is for**, only when your code says it, scrambled. See below.

The name of an input is sent only when your tool's own definition contains that name.

## Who a call is for

Optional, and recommended. With it you can see the numbers for one user, one account, or an ID of your own naming, such as a project. MCP has no user ID and every server keeps it somewhere else, so one setting says where yours is:

```java
new MindTheDragonsFilter(options)
    .identify(request -> Identity
        .user(request.getRemoteUser())                          // where your sign-in keeps the user
        .account((String) request.getAttribute("organization")));
```

1. `identify` is given the request (`HttpServletRequest`) after your sign-in has looked at it, only for a request that calls a tool, and only once your server has written its answer. It runs on the thread of the request, which waits for it, so only read what your sign-in already put on the request. If it throws, the call is recorded without IDs. On a server over standard input and output there is no request: there `identify` is a setting of `Options` that takes nothing, and one that takes longer than two seconds is not waited for.
2. The user and the account are the two names every screen knows. `with("project", id)` adds up to three more of your own naming. Use your own ID for a user, not an email address. Never give a key, a token or a session ID as an ID.
3. **Every ID is scrambled on your server before it is sent** (HMAC-SHA-256, cut to 32 hex characters). The secret is your server's key, or `idSecret` if you set one. Mind the Dragons cannot turn a scrambled ID back.
4. Real IDs are off by default. You can turn them on in the app for one name, such as "user". Only a plain ID is then sent as it is, never an email address. `neverSendRealIds` rules it out, whatever is turned on in the app.
5. To tell new users from existing ones, add `.userCreated(instant)` with when the user's account was created. The date never leaves your server. Only "new: yes or no" does.
6. A tool's own code can also say it at the moment it knows:

```java
MindTheDragons.identify(new Identity().with("project", project.id()));
```

It adds to what `identify` says. It works where a tool runs on the thread of its request: with Spring AI's MCP server on Spring MVC, and with the official package's `HttpServletMcpTransport`. The official package's two older servlets run a tool on another thread. There, hand the request to your tool and name it:

```java
// when you build the servlet:
.contextExtractor(request -> McpTransportContext.create(Map.of("request", request)))

// in the tool:
MindTheDragonsFilter.identify((ServletRequest) exchange.transportContext().get("request"), Identity.user(userId));
```

On a server over standard input and output neither does anything: use the `identify` setting there.

## Long jobs

Some tools start a job that takes minutes and answer "still working". That answer is not a success and not a failure.

1. A server that uses MCP's own tasks needs no setting.
2. A server with its own "still working" answer adds one setting:

```java
.stillWorking((answer, tool) ->
    answer.get("structuredContent") instanceof Map<?, ?> structured && "running".equals(structured.get("status")))
```

It is given the tool's answer as MCP writes it, as a `Map`, and the tool's name. It runs after the answer has gone out. Only the yes or no is used. Nothing from the answer is sent.

## Switches in the app

Some things are turned on in the Mind the Dragons app, with no change to your code. Each is off until you turn it on.

**Values agents send.** On the page of a tool you choose, input by input: don't collect values (the default), collect values of rejected calls, or collect values of every call. A value goes through a filter for secrets on your server before it leaves: an input whose name says it is private is never sent, a value that looks like a key, a token or a sign-in is not sent, email addresses and long numbers inside a text are replaced by a marker, and the text is cut to 200 characters. A filter cannot recognise every secret. `neverSendValues` rules all of this out.

**Error messages.** The message a failed call answered with, after the same filter. `neverSendValues` rules it out too.

**Real IDs.** See [Who a call is for](#who-a-call-is-for).

**What agents see.** "Likes", "Reasons for calls", "What is missing", "Feedback" and "AI model name" add an optional input or a tool to your server, so your code has to allow them first, once, with `.allowAppSwitches(true)`. Without it nothing in the Hatchling ever touches a request or an answer. With it:

1. While a switch is on in the app, your server's list of tools goes out with what the switch adds. While "Likes", "Reasons for calls", "What is missing" or "Feedback" is on, your server's introduction (`instructions`) also has a short text that asks agents for it, after your own opening lines. Your own text is not changed.
2. What a switch adds to a call is taken out before your server sees the call. A request with nothing of ours in it reaches your server byte for byte.
3. A call to an added tool goes to your server first, so your own sign-in still decides who gets an answer. Your server has no such tool and says so, and only then does the agent get the added tool's answer. An answer in which your server refuses the request for another reason goes out as it is.
4. It never waits on the network. Everything it adds has a name that starts with `mindthedragons_`. A tool that has an input of the same name itself is left alone.
5. So that a server that has just started knows which switches are on, the Hatchling keeps that in a small file in the cache folder of the computer it runs on (`mindthedragons/switches-….json`). The file holds six yes-or-no values and a time, and nothing else.

## The plain function

For a server the one line does not cover, your code tells a recorder about each tool call:

```java
Recorder recorder = MindTheDragons.createRecorder(new RecorderOptions()
    .key(System.getenv("MINDTHEDRAGONS_KEY"))
    .tools(toolsJson));

// after a tool call has answered:
recorder.record(Call.of("list_sightings", Outcome.INVALID_ARGUMENTS)
    .invalidInput("start_date", "wrong_format")
    .duration(took));
```

`record` only adds to a list in memory and never throws. Sending happens in the background. `tools` is your server's list of tools as it gives it to AI apps: as JSON text, or as a list of maps. Who the call is for goes in `.identity(...)`.

## Settings

Settings of `Options` (and of `RecorderOptions`, which has the first two, `tools`, `idSecret`, the three that start with `never`, `timeout` and `httpClient`):

| Setting | What it does |
|---|---|
| `key` | The key for this server. With no key the Hatchling does nothing. |
| `endpoint` | Optional. The address records are sent to. Without it that is `https://ingest.mindthedragons.com`. Records always go out over `https://`, also when the address is given without it or with `http://`. Only a stand-in on the same computer (`localhost`) is reached over `http://`. An address that cannot be used is mentioned once in the server's log, and nothing is sent. |
| `tools` | Your server's tool definitions, as it lists them. Optional: without it they are read from the server's own answers to `tools/list`. |
| `path` | Behind a servlet: only requests to this path are looked at. Default: paths that end in `/mcp`, and requests that an AI app marks as MCP in their headers. |
| `identify` | Says who a call is for, on a server over standard input and output. Behind a servlet it is set on the filter. |
| `idSecret` | A secret of your own that IDs are scrambled with. Without it the server's key is used, and scrambled IDs start over when the key is replaced. |
| `stillWorking` | For a server with long jobs that has its own way of answering "still working". |
| `allowAppSwitches` | Allows the switches in the app that add an input or a tool. |
| `neverSendValues` | Makes sure no value an agent sends and no error message ever leaves your server. It also rules out the switches that add an input or a tool. |
| `neverSendRealIds` | Makes sure no ID ever leaves your server unscrambled. |
| `neverSendAddress` | Makes sure nothing about where your server is reached is sent. |
| `timeout` | How long one try at sending may take. Default 10 seconds. |
| `httpClient` | The client records are sent with (`java.net.http.HttpClient`). Optional. |

## What it runs on

Java 17 or later. Behind a servlet it needs Jakarta Servlet 5 or later, which your server already has. It is tested on Java 17 and Java 25 with the official MCP package (`io.modelcontextprotocol.sdk:mcp` 2.2.1) on Tomcat 11 and Jetty 12, in its three ways of serving on the web and over standard input and output, and with Spring AI's MCP server starter for Spring MVC, 2.1.1 on Spring Boot 4.2 and 1.1.8 on Spring Boot 3.5, with AI apps that speak MCP 2025-11-25 and MCP 2026-07-28.

## Known limits

1. A call to a tool name your server does not have is not recorded.
2. A failed call is recorded only once your server's tools are known, from its answer to `tools/list` or from `tools`.
3. A request of more than 256 KB is not recorded. An answer is read up to 2 MB.
4. An AI app that speaks MCP 2025-11-25 or older says its name once, when it connects. On a server that keeps no sessions, its calls arrive without the app's name. The `User-Agent` header is still sent.
5. With the switches allowed, an answer is only changed when your server sends it as plain JSON or as an event stream, not packed, and a request of more than 1 MB is handed on as it arrived.
6. A request, a list of tools or an introduction that is changed is written out again as JSON. Its numbers and the order of its names stay as they were written.
7. There is no one line yet for a server that is not behind a servlet, such as one on Spring WebFlux, Quarkus, Micronaut or Ktor. Use the plain function there.
8. When your server answers a request that is not valid JSON by writing out its own stack trace, that trace holds one more line, the filter's.
9. It does not promise that every record arrives. A server that is stopped the moment after a call, as some AI apps stop a server over standard input and output, can lose the calls of its last second.

## Working on the Hatchling

```sh
mvn test
```

Security reports: security@mindthedragons.com.

## Licence

Apache-2.0. See `LICENSE`.
