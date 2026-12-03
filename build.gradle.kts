plugins {
  id("toolbox.plugin.android")
}

android {
  namespace = "com.self.gkd"
}

toolboxPlugin {
  id = "gkd"
  name = "跳广告"
  version = "1.0.1"
  entryClass = "com.self.gkd.GkdPlugin"
  minHostApi = 2
  githubRepo = "haaharden/toolbox-plugin-gkd"
}

dependencies {
  implementation(libs.okhttp)
}
