- **The Ubuntu package starts on Java 25 when the machine's default Java is older (B-1112).** `/usr/bin/fukuii` took
  `JAVA_HOME`, then the `java` on the PATH, and stopped with `Unrecognized VM option` when that was an older Java. It
  now uses the OpenJDK 25 the package depends on in that case; `FUKUII_JAVA_HOME` names another Java to use.
