- **The Ubuntu package starts on Java 25 when the machine's default Java is older (B-1112).** `/usr/bin/fukuii` took
  `JAVA_HOME`, then the `java` on the PATH, and stopped with `Unrecognized VM option` when that was an older Java. It
  now takes the first of `JAVA_HOME`, the `java` on the PATH and the JDKs under `/usr/lib/jvm` that is Java 25 or
  newer; `FUKUII_JAVA_HOME` names the Java to use instead.
