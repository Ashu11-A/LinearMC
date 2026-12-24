// codec: LinearRegionFile, zstd/LZ4 codec, direct streams, envelope codec.
dependencies {
    api(project(":format"))
    api(project(":config"))
    api(project(":flush")) // file-level timing/stats forwarding (flush never depends back on codec)
    // Tests exercise the converter round-trip (reverse path reads linear files).
    testImplementation(project(":convert"))
    implementation("at.yawk.lz4:lz4-java:1.10.1")
    implementation("com.github.luben:zstd-jni:1.5.6-8")
    implementation("net.openhft:zero-allocation-hashing:2026.0")
    implementation("org.slf4j:slf4j-api:2.0.17")
}
