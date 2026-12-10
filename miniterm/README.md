# miniterm

`miniterm` is the legacy Java 8+ implementation of the [miniterm](../README.md) library — a minimal (~25KB) low-level terminal access library for Java.

Its Java module name is `org.codejive.miniterm`, the same as [`miniterm-ffm`](../miniterm-ffm/README.md), so you can swap one artifact for the other on the module path without changing `module-info.java`.

It works in GraalVM native images without extra configuration: the jar includes the reachability metadata it needs.

## Usage

```java
import org.codejive.miniterm.Terminal;

public class Example {
    public static void main(String[] args) throws Exception {
        try (Terminal terminal = Terminal.create()) {
            // Do terminal stuff here...
        }
    }
}
```

On Unix, `Terminal.create()` requires a controlling terminal. Terminal reads, writes, and `stty`
use `/dev/tty`, so the application can redirect stdin and stdout independently.

### Get terminal size

```java
var size = terminal.size();
System.out.println("The size of the terminal is " + size);
```

### Read key presses

```java
terminal.enableRawMode();
while (true) {
    int key = terminal.read(1000);
    if (key == -1 || key == 3) { // Ctrl+C
        break; // End of stream
    } else if (key >= 0) {
        System.out.println("Key pressed: " + key);
    }
}
```

## Adding the dependency

### JBang

```java
//DEPS org.codejive.miniterm:miniterm:0.2.1
```

### Maven

```xml
<dependency>
    <groupId>org.codejive.miniterm</groupId>
    <artifactId>miniterm</artifactId>
    <version>0.2.1</version>
</dependency>
```

### Gradle

```kotlin
implementation("org.codejive.miniterm:miniterm:0.2.1")
```

## Building

```bash
./mvnw clean install
```

## Running examples

The `examples/` folder in the project root contains several ready-to-run examples. Use the provided scripts to pick and run one interactively:

**Linux/macOS:**

```bash
./examples/run
```

**Windows:**

```batch
examples\run.bat
```

The scripts will list the available examples and let you choose one to run:

- **FunShootingGallery** - simplistic game showing usage of the different APIs
- **PrintAnsi** — prints the the ANSI sequence of each key pressed
- **PrintCaps** — prints the capabilities that the terminal supports
- **PrintColors** — detects and prints the colors that the terminal supports
- **PrintKeys** — prints the code of each key pressed
- **PrintMouse** — prints mouse events
- **PrintSize** — prints the current terminal dimensions
- **WatchSize** — watches and prints terminal size changes in real time
