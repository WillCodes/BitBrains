/**
 * Bitbucket accounts: adding and removing them, storing their tokens in the IDE's credential store, matching a
 * project's git remotes to an account, and supplying credentials to the REST client.
 *
 * The types at this package's root (credentials, the account registry, account management, scopes, the project's
 * default account, remote URL recognition and the repository resolver) use only
 * the domain model, so the data layer can depend on them while this package's implementation uses the data
 * layer to check tokens. To keep that cycle out of object construction, each side looks the other's services up
 * when it uses them, never in a constructor or field initialiser.
 */
package org.willcodes.bitbrains.core.account
