Methods and classes should have Javadoc comments. They are for the use of the
client, giving the information that client code needs in order to use them
correctly: no more, no less.  A spec should be a self-contained, concise, and
- to the extent possible - stable and accurate specification of the thing it is
attached to.  Explanations to the client about how the code works belong
inside the method body if needed at all, not in the Javadoc. Explanations of
how the code is used by the rest of the program can be given interactively at
the console; they normally do not belong in the spec. Explanations of how the
changes to the code address a bug that was to be fixed do not belong in the
code; they should go either to the user at the console or into commit
messages.

We avoid defensive programming and rely instead on clear and intuitive
specifications of what methods guarantee. We keep specifications and
implementations in sync.

We use American English.

We use checked exceptions for exceptions that a transaction might be
able to recover from.  Unchecked exceptions are only for things that
will abort the entire transaction - usually things that can happen only
if there is a bug in the code. Exceptions indicating a bug in the code
should be provided to the ExceptionReporter.

Test cases are important, and where feasible, bug fixes should be
accompanied by test cases whose success is changed by the bug fix.

We generally follow the DRY principle unless it makes the code harder
to understand.
