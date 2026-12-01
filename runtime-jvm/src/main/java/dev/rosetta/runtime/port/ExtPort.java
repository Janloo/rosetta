package dev.rosetta.runtime.port;

import dev.rosetta.runtime.core.Opt;
import dev.rosetta.runtime.core.Outcome;

import java.util.List;

/**
 * Foreign ecosystem capability port (Polyglot Dependency Bridge #1: Maven/JVM).
 */
public interface ExtPort {

    String coordinate();

    Outcome<Opt<Object>> call(String op, List<Object> args);
}
