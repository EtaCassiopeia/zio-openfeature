# Transactions

A transaction runs a block of code with a consistent view of your flags: it can **override** flags without touching the
provider, **cache** each flag so every read sees the same value, and **record** every flag the block read.

`transaction` exists on Scala 3 only; on Scala 2.13 use `transactionEither` (see [Errors](#errors)).

![A transaction block: an overridden flag is served without calling the provider; the first read of another flag calls the provider and is cached; the repeat read is served from the cache; every read is recorded and returned in the TransactionResult.](assets/transaction.svg)

## A first transaction

```scala
--8<-- "Transactions.scala:basic"
```

`transaction` returns a `TransactionResult` with the block's result and what it read. Keys without an override go to
the provider:

```scala
--8<-- "Transactions.scala:mixed"
```

### Parameters

| Parameter | Default | Meaning |
|---|---|---|
| `overrides` | `Map.empty` | flag key → value to serve instead of asking the provider |
| `context` | `EvaluationContext.empty` | context for every evaluation in the block |
| `cacheEvaluations` | `true` | serve repeated reads of a key from the transaction |
| `nested` | `NestedPolicy.Fail` | what to do inside another transaction; see [nesting](#nesting) |

```scala
--8<-- "Transactions.scala:with-context"
```

In the [merge order](context.md#how-levels-merge) the transaction context ranks just above the global context: the
client context, a context source, `withContext` and the call's own context all win over it.

## Overrides

An override is served as is, with reason `Cached`; the provider is not asked, even while it is not ready. That makes
overrides a way to force known values in tests or during an outage. An override of the wrong type fails the read with
`OverrideTypeMismatch`:

```scala
--8<-- "Transactions.scala:type-mismatch"
```

A [custom flag type](typed-flags.md) can be overridden with its value or with the value the provider would store:

```scala
--8<-- "Transactions.scala:custom-type"
```

## Caching

With `cacheEvaluations = true` (the default), the first read of a key calls the provider and the next reads of that
key in the block are served from the transaction with reason `Cached`, keeping the first read's variant and flag
metadata. The block sees one value per flag and kind of read (`Boolean`, `String`, numbers, `Object`) even if the flag
changes meanwhile.

```scala
--8<-- "Transactions.scala:caching"
```

??? note "Caching details"
    - The cache is keyed by flag key and kind of read, not by context: a second read with a different context gets the
      cached value.
    - When two fibers read a key at the same time, both may call the provider. The first value recorded is served to
      both, and the other read has reason `Cached`.
    - An answer that carries an error code (such as `FLAG_NOT_FOUND`) is recorded but never served from the cache.
      Nor is an answer that only a read whose `after` hook died was given.
    - A value whose [custom type](typed-flags.md) throws from `encode` is returned and recorded, but not served from
      the cache: a re-read goes to the provider, also as another type of the same kind, so the flag can change within
      the block.
    - A key read again as another type is served from the cache only when both reads are numeric and the cached value
      converts (an `Int` read as a `Long`). A value cached as a `String` is never served to a `Boolean` or numeric read,
      nor the reverse: the first read of each kind goes to the provider, which answers as it would outside a
      transaction, and its answer is cached for that kind. All numbers are one kind.
    - A read whose type cannot use the value held for its kind goes to the provider every time, and its answer is not
      cached: an `Int` read of a cached `2.5`, or a [custom type](typed-flags.md) that rejects the cached string.

## What a transaction returns

```scala
--8<-- "Transactions.scala:result"
```

`TransactionResult` holds `result` (the block's result), `evaluatedFlags` (key → `FlagEvaluation`, for every flag read;
a cached re-read adds no second entry) and `overriddenFlags` (keys served from an override). The rest are helpers over
those: counts, membership checks, `toValueMap`, `map`. A `FlagEvaluation` holds `key`, `value`, the full `resolution`,
`wasOverridden` and a `timestamp`.

`evaluatedFlags` holds one entry per key: the first answer without an error code, or the last error if there is none.
Later answers for that key are not shown; to audit every read, use a [hook](hooks.md). With `cacheEvaluations = false`
it is the last answer.

An entry for a read that got an error code has your default as `value` and the error on `resolution`. So `toValueMap`
can hold values no provider served: for an audit, check `resolution.errorCode`.

A read whose [`after` hook died](hooks.md#failing-hooks) is recorded the same way, with code `GENERAL`, unless another
read in the block was served the answer: then the answer stays. A read that failed otherwise (provider not ready,
timeout, a value that does not decode, a `before` hook that died) is not recorded.

## Errors

On Scala 3, `transaction` fails with your block's error or a `TransactionError` (a union type). `transactionEither`
keeps them apart, with your error as `Left` and the transaction's as `Right`. On Scala 2.13, which has no union
types, `transaction` does not exist: use `transactionEither`.

```scala
--8<-- "Transactions.scala:either"
```

## Nesting

By default, opening a transaction inside another fails with `NestedTransactionNotAllowed` before the inner block runs.
With `nested = NestedPolicy.Reuse`, the inner call joins the outer transaction, which makes a transaction safe to use
as middleware around code that may open its own.

```scala
--8<-- "Transactions.scala:nested"
```

!!! warning
    Under `Reuse` the inner call's `overrides`, `context` and `cacheEvaluations` are ignored, and its result describes
    the outer transaction so far. The transaction ends when the outer block returns, also for a fiber still inside an
    inner one.

## Fibers

A transaction belongs to the fiber that opened it and to the fibers it forks, which use its overrides and cache and
record their reads in it. Other fibers are not affected. Joining a fiber gives you its result, not its transaction: the
joining fiber stays in its own, or in none.

```scala
--8<-- "Transactions.scala:fibers"
```

A forked fiber is in the transaction until the block returns, however it ends. One still running after that is in no
transaction: it reads from the provider, its reads are not recorded, and it can open a transaction of its own. A read
already under way when the block returns finishes with the context it started with and is not recorded. To keep the overrides for a
fiber, keep the block open, for example by joining the fiber inside it.

## Is there a transaction?

```scala
--8<-- "Transactions.scala:state"
```

| Method | Outside a transaction | Inside one |
|---|---|---|
| `inTransaction` | `false` | `true` |
| `transactionEvaluations` | `None` | `Some(flags read so far)` |
| `currentEvaluatedFlags` | `Map.empty` | flags read so far |

For an audit record prefer `transactionEvaluations`: it cannot confuse "no transaction" with "no flags read".
