# Changelog

[babashka.artifact](https://github.com/babashka/babashka.artifact): download and cache platform-specific binaries for Clojure libraries

## Unreleased

- Read an archive from the classpath if `:url` starts with `classpath:`
- Start the `Downloading` message with `[babashka.artifact]`

## 0.1.1

- Fix a delay of up to a minute at JVM exit after unpacking a tar.gz file

## 0.1.0

- Initial release
