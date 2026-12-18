def generated = new File(basedir, 'target/generated-sources/javaasync/demo')
assert new File(generated, 'Greeter.java').isFile()
assert new File(generated, 'Greeter.java.jasyncmap').isFile()
assert new File(generated, 'Greeter.java.smap').isFile()
assert new File(basedir, 'target/generated-test-sources/javaasync/demo/AsyncSum.java').isFile()
assert new File(basedir, 'target/javaasync/generate.properties').isFile()

// The second build changes nothing, so nothing is translated again.
def log = new File(basedir, 'build.log').text
assert log.contains('is up to date') : 'the second build should find the generated sources up to date'
return true
