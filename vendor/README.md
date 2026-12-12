# Vendored libraries

Exact copies of the library versions that production was built with. Vendored
because these commits are not on any maintained branch (or, for biff.sqlite, the
repo no longer exists), so a git dep could stop resolving.

| dir           | source                                                        |
|---------------|---------------------------------------------------------------|
| biff/         | github.com/jacobobryant/biff @ 0e1e207df27acb1758ec3604eb56af50b7bb47ea (repo root) |
| biff.sqlite/  | github.com/jacobobryant/biff.sqlite @ 64a643552385210fa98db6d2756bb19e18684bea (repo deleted) |
| biff-tasks/   | github.com/jacobobryant/biff @ c53c273c7e1a1773a57f9df6750a7c4448e47052, libs/tasks |

Only deps.edn, src and license files were copied. Don't edit these; upgrade by
migrating to the published com.biffweb 2.x libs instead.
