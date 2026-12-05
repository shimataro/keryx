# App-specific R8 rules for the release build (see buildTypes.release in build.gradle.kts).
# No keep rules are needed: the app uses no reflection, and the libraries that do ship their own.

# Keep line numbers so a stack trace can be retraced with the variant's mapping.txt, without
# exposing the original source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
