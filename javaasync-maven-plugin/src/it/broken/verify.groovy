def log = new File(basedir, 'build.log').text
assert log.contains('Broken.jasync:8:') : 'the error names the file and line'
assert log.contains('JA0001') : 'the error has a JavaAsync code'
assert log.contains('JavaAsync: 1 error')
return true
