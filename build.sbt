scalacOptions ++= Seq(
  "-feature", "-deprecation", "-Wunused:imports" ,
//  "-Xprint:postInlining", "-Xmax-inlines:100000",
)

// Sibling libraries are consumed as published artifacts. Jackson 2 is
// Armeria's internal stack; commons-json owns Jackson 3, so no version pin is
// needed here.
lazy val thorium = project
  .in(file("."))
  .settings(
    name := "thorium",
    organization := "com.greenfossil",
    version := "0.11.4-RC1",
    scalaVersion := "3.8.3",

    libraryDependencies ++= Seq(
      "com.greenfossil" %% "htmltags" % "1.4.1",
      "com.greenfossil" %% "commons-json" % "1.5.0",
      "com.greenfossil" %% "data-mapping" % "1.4.1",
      "com.greenfossil" %% "commons-i18n" % "1.4.0",
      "com.greenfossil" %% "typesafe-config-ext" % "1.4.0",
      "io.projectreactor" % "reactor-core" % "3.8.8",
      "com.linecorp.armeria" % "armeria" % "1.42.0",
      "com.linecorp.armeria" % "armeria-logback" % "1.42.0",
      "org.overviewproject" % "mime-types" % "2.0.0",
      "io.github.yskszk63" % "jnhttp-multipartformdata-bodypublisher" % "0.0.1",
      "org.slf4j" % "slf4j-api" % "2.0.20",
      "com.microsoft.playwright" % "playwright" % "1.64.0" % Test,
      "ch.qos.logback" % "logback-classic" % "1.6.6" % Test,
      "org.scalameta" %% "munit" % "1.3.6" % Test,
      "org.scala-lang" %% "scala3-compiler" % scalaVersion.value % Test
    )
  )

// `jdk.httpclient.allowRestrictedHeaders` is read EXACTLY ONCE — in the static initializer of
// jdk.internal.net.http.common.Utils. It therefore has to be set before ANY test touches HttpClient,
// and neither of the two obvious ways does that here:
//   * `javacOptions += "-D…"` is inert: javac does not read JVM system properties.
//   * `Test / javaOptions += "-D…"` is inert too: javaOptions apply only when forking, and this build
//     runs tests in-process.
// Setting it from a suite's class body loses a race instead: with suites running concurrently in one
// JVM, any of the ~10 HttpClient-using suites may initialise Utils first, and every later
// setProperty is ignored — which surfaced as `IllegalArgumentException: restricted header name:
// "content-length"` in CSRFGuardModule_FormData_Isolation_Suite. `Tests.Setup` runs once, in the test
// JVM, before suites are scheduled, so ordering no longer matters.
Test / testOptions += Tests.Setup(() =>
  System.setProperty("jdk.httpclient.allowRestrictedHeaders", "content-length"))

//https://www.scala-sbt.org/1.x/docs/Publishing.html
ThisBuild / versionScheme := Some("early-semver")
