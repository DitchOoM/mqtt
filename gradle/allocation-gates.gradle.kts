// The allocation gates compare bytes, to the byte. In the JVM that runs all the other tests the numbers depend on what ran before them:
// a call site that has seen many types is not inlined, and an object that escape analysis removes elsewhere is allocated. On a slow machine
// the compiler may also still be working while a gate counts. So each gate class has a JVM of its own, which waits for its compiler (-Xbatch).
// They run before jvmTest, so whoever runs the tests runs the gates.
val jvmTest = tasks.named<Test>("jvmTest")
val jvmAllocationTest =
    tasks.register<Test>("jvmAllocationTest") {
        description = "Runs the allocation gates, each class in a JVM of its own"
        group = "verification"
        testClassesDirs = jvmTest.get().testClassesDirs
        classpath = jvmTest.get().classpath
        useJUnitPlatform()
        javaLauncher.set(jvmTest.get().javaLauncher)
        jvmArgs("-Xbatch")
        setForkEvery(1)
        filter { includeTestsMatching("*AllocationGate*") }
    }
jvmTest.configure {
    dependsOn(jvmAllocationTest)
    filter { excludeTestsMatching("*AllocationGate*") }
}
