# Changes

## 0.1.0

The first version.

- The one line for a server behind a servlet, `MindTheDragonsFilter`: Spring Boot and Spring MVC, Tomcat, Jetty and every other servlet container, with the official MCP package, Spring AI's MCP server, or a server you wrote yourself.
- `MindTheDragons.trackStdio`, for a server that is not reached over the web, such as one over standard input and output.
- The plain function, `Recorder`, for every other server.
- `identify`, to say who a call is for, as a setting and from inside a tool. IDs are scrambled on the server before they are sent.
- `allowAppSwitches` allows the switches in the app that add an input or a tool: likes, reasons for calls, AI model name, what is missing and feedback.
- By default no input value and nothing a tool sent back leaves the server.
