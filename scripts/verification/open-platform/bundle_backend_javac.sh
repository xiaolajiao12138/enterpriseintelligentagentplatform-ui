#!/bin/sh
set -eu

repo_dir="$(CDPATH= cd -- "$(dirname -- "$0")/../../.." && pwd)"
output_dir="$repo_dir/evidence/open-platform/bundle-backend/javac"
mkdir -p "$output_dir"

classpath="$repo_dir/server/target/classes:/Users/star/.m2/repository/org/springframework/spring-context/6.1.15/spring-context-6.1.15.jar:/Users/star/.m2/repository/org/springframework/spring-beans/6.1.15/spring-beans-6.1.15.jar:/Users/star/.m2/repository/org/springframework/spring-core/6.1.15/spring-core-6.1.15.jar:/Users/star/.m2/repository/org/springframework/spring-jcl/6.1.15/spring-jcl-6.1.15.jar:/Users/star/.m2/repository/org/springframework/spring-web/6.1.15/spring-web-6.1.15.jar:/Users/star/.m2/repository/org/springframework/spring-webflux/6.1.15/spring-webflux-6.1.15.jar:/Users/star/.m2/repository/io/projectreactor/reactor-core/3.6.12/reactor-core-3.6.12.jar:/Users/star/.m2/repository/org/reactivestreams/reactive-streams/1.0.4/reactive-streams-1.0.4.jar"

javac -proc:none -encoding UTF-8 -cp "$classpath" -d "$output_dir" \
  "$repo_dir/server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceBundleService.java" \
  "$repo_dir/server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceBundleController.java"
printf '%s\n' 'BUNDLE_BACKEND_JAVAC_PASSED'
