# ansiparser

`ansiparser` is a compact (~5KB) Java 8+ ANSI escape sequence parser, part of the [miniterm](../README.md) project.

It provides a finite-state-machine parser that correctly handles all common ANSI/VT escape sequences — CSI sequences, OSC/DCS string commands, charset designators, and plain two-character sequences — with built-in DoS protection against runaway sequences.

## Usage

Two entry points are available depending on whether you prefer a stateless or stateful style.

### Stateless — `AnsiParser`

`AnsiParser.parse(IntSupplier)` reads the next token from any `IntSupplier` that returns bytes or Unicode code points. Negative values follow the rule of `IntReader`: `-1` (`IntReader.EOF`) is end of input, `-2` (`IntReader.TIMEOUT`) means nothing arrived in time, and any other negative value is a signal from the source (such as `miniterm`'s `Terminal.RESIZED`). The parser passes signals up unchanged; code that doesn't understand one skips it.

```java
import org.codejive.miniterm.ansiparser.AnsiParser;

// Supply characters from wherever you want
IntSupplier source = () -> inputStream.read();

String token;
while ((token = AnsiParser.parse(source)) != null) {
    if (token.startsWith("\u001b")) {
        System.out.println("Escape sequence: " + token.substring(1));
    } else {
        System.out.println("Plain char: " + token);
    }
}
```

### Stateful — `AnsiReader`

`AnsiReader` wraps an `IntSupplier` and lets you call `read()` repeatedly on the same instance.

```java
import org.codejive.miniterm.ansiparser.AnsiReader;

AnsiReader reader = new AnsiReader(() -> inputStream.read());

String token;
while ((token = reader.read()) != null) {
    System.out.println("Token: " + token);
}
```

To avoid allocating a `String` per token, use the `Appendable` overload:

```java
StringBuilder sb = new StringBuilder();
int result;
while ((result = reader.read(sb)) >= 0 || sb.length() > 0) {
    System.out.println("Token: " + sb);
    sb.setLength(0);
}
```

### Decoding UTF-8 — `AnsiReader.forUtf8()`

Terminals deliver input as bytes, so a non-ASCII character such as `é` or `😀` arrives as several values.
Create the reader with `AnsiReader.forUtf8(...)` to decode the bytes as UTF-8, so each token holds whole
characters. This is the usual way to read a terminal. Use the constructor only for a source that needs no
decoding.

```java
AnsiReader reader = AnsiReader.forUtf8(() -> inputStream.read());
```

Timeouts and EOF pass through unchanged, and a timeout in the middle of a character resumes on the next
read, so keep one reader per input stream. Malformed input becomes U+FFFD. Terminal query responses are
ASCII and are unaffected. Legacy X10 mouse reports are not UTF-8, so read those with the constructor, or
better, use the SGR mouse encoding.

The decoding is done by `CodepointReader`, an `IntReader` that turns bytes into Unicode code points. Use it
directly when you want characters without tokenizing, or with the stateless `AnsiParser`
(`AnsiParser.parse(new CodepointReader(source))`); keep that instance across calls for the same reason.

### Pairing with `miniterm`

`ansiparser` is designed to work naturally alongside `miniterm` or `miniterm-ffm`:

```java
import org.codejive.miniterm.Terminal;
import org.codejive.miniterm.ansiparser.AnsiReader;

try (Terminal terminal = Terminal.create()) {
    terminal.enableRawMode();
    AnsiReader reader = AnsiReader.forUtf8(() -> terminal.read(1000));
    String token;
    while ((token = reader.read()) != null) {
        if (token.isEmpty()) {
            // Timeout
        } else if (token.equals("\u001b[A")) {
            System.out.println("Up arrow");
        } else if (!token.startsWith("\u001b") && token.charAt(0) == 3) {
            break; // Ctrl+C
        }
    }
}
```

## Adding the dependency

### JBang

```java
//DEPS org.codejive.miniterm:ansiparser:0.2.1
```

### Maven

```xml
<dependency>
    <groupId>org.codejive.miniterm</groupId>
    <artifactId>ansiparser</artifactId>
    <version>0.2.1</version>
</dependency>
```

### Gradle

```kotlin
implementation("org.codejive.miniterm:ansiparser:0.2.1")
```

## Building

```bash
./mvnw clean install
```
