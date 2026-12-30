# Making a release

1. Raise the version at the top of `app/build.gradle.kts`.
2. Commit and push. Nothing runs on GitHub: the script below runs the tests on your own computer.
3. Write what changed, in a few plain lines, in a file. Arrow shows it when it offers the update.
4. Run `bash release.sh notes.txt`.

The script tests, builds, checks the signature and publishes. Every phone with Arrow then offers the update.

Releases are signed with `arrow-signing/arrow.keystore` in the home folder. **Keep a copy of that file somewhere safe and private.** Without it no update can ever install over the released app, and whoever has it can make updates that phones accept. It is not in this repository or on GitHub.
