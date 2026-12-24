# BitBrains

BitBrains is an IntelliJ Platform plugin for reviewing Bitbucket pull requests without leaving the IDE. It works with
**Bitbucket Cloud**. Support for **Bitbucket Data Center** is experimental: it has not yet been tried on a real server.

BitBrains is not affiliated with or endorsed by Atlassian or JetBrains.

**Built with AI.** The code, tests and documentation of this plugin were written by AI agents (Anthropic's Claude),
directed by the author, who also tried it out in the IDE. It is provided as is, so please review it before relying on
it.

## What it does

- Lists, searches and filters the pull requests of the project's repository in a tool window.
- Shows a pull request's details, changed files, commits and timeline, and its changes in the IDE's diff viewer.
- Reads and writes comments, replies, suggestions and tasks in the timeline, in the diff and, on a checked-out pull
  request branch, in the editor.
- Saves new comments and tasks as local drafts by default, until you publish them one at a time or together; the button's
  dropdown posts at once. The setting is *Write new comments and tasks as drafts*.
- Approves, requests changes, merges, declines and edits pull requests, and creates new ones.
- Checks out pull request branches, also into a separate worktree; shares a project on Bitbucket
  (off by default).
- Notifies you about reviews, comments, tasks and builds, and shows details of Jira issues named in pull requests.
- Optionally lets AI agents connected to the IDE read pull requests and prepare drafts for you to review.

What the two servers offer differs. On Data Center, for example, tasks are comments, and resolving comment threads and
build results are not offered.

## Requirements

| | Version |
|---|---|
| IDE | IntelliJ IDEA 2026.3 (build 263) or later, with the bundled Git plugin enabled |
| Bitbucket Cloud | bitbucket.org |
| Bitbucket Data Center (experimental) | 9.3 or later (older servers are refused at sign-in); built against the documented REST API of 10.2, not yet tried on a real server |

## Install

1. Download the plugin's zip file from the release. Do not unpack it.
2. In the IDE open **Settings | Plugins**, click the gear icon and choose **Install Plugin from Disk…**
3. Choose the zip file.

## Sign in

Open **Settings | Version Control | Bitbucket** and add an account. Tokens are kept in the IDE's password
storage, never in the project or in the plugin's settings files.

### Bitbucket Cloud

Create an Atlassian **API token with scopes** for Bitbucket. App passwords are not used.

| Scope | Needed for |
|---|---|
| `read:repository:bitbucket` | required |
| `read:pullrequest:bitbucket` | required |
| `write:pullrequest:bitbucket` | required |
| `read:user:bitbucket` | required |
| `read:workspace:bitbucket` | optional: mentioning people by name, searching for reviewers, and choosing the workspace when sharing a project (off by default) |
| `admin:repository:bitbucket` | optional: sharing a project, which is off by default and creates a repository. It is a broad permission that nothing else here needs; leave it out if you do not share projects |

### Bitbucket Data Center (experimental)

This was built from the server's documentation and has not yet been tried on a real server. To turn it off, see
[Experimental features](#experimental-features).

To add an account, enter the server's address and an **HTTP access token**, created in Bitbucket under *Manage account | HTTP access
tokens*. *Repository read* is enough to read pull requests; *Repository write* is needed to comment and
approve. Whether a token may merge depends on what your server allows it; when the server refuses, the plugin shows the
server's reason.
Use an `https` address: with `http` the token is sent unencrypted, and the plugin asks before it does that.

## Experimental features

These can be switched off, or on, as a whole under *Experimental* at the bottom of **Settings | Version Control |
Bitbucket**. A change takes effect on **Apply**, without a restart, and stays on this computer.

| Switch | Default | While it is off |
|---|---|---|
| Bitbucket Data Center support | on | Accounts on such servers are hidden and their pull requests closed. Nothing stored is deleted. |
| Jira integration | on | Issue keys are plain text, and nothing is requested from Jira. The site and token are kept. |
| Activity notifications | on | Nothing is checked in the background, and there are no notifications about others' activity. The list and the pull request you come back to are still read again. |
| Share Project on Bitbucket | off | The action is not offered, and sign-in does not list the scope it needs. |

## Agent tools

When the IDE's MCP Server plugin is enabled, agents you connect to it can use BitBrains tools. Reading, local drafts and
opening things in the IDE are on from the start; **everything that changes something on Bitbucket is off until you switch
it on**. The switches are under **Settings | Version Control | Bitbucket | AI Agents**.

| Switch | What it allows |
|---|---|
| AI features | Everything here. When off, agents cannot use BitBrains and *Review with Agent* is hidden. |
| Let connected agents use BitBrains tools | The tools below. While it is off, agents get none of them. |
| Read pull requests | Details, changed files, diffs, comments, tasks, builds and merge checks |
| Write drafts for you to review | Comments, replies and tasks that stay on your machine, marked as written by an agent, until you review them |
| Open pull requests and files in the IDE | Opening pull requests, files, comments and tasks in the IDE |
| Actions on Bitbucket | Publish accepted drafts, post comments, resolve threads, resolve tasks, approve, request changes, merge, decline. Each has its own switch, off by default, and asks you every time unless you choose otherwise. |

Pull request text is written by other people and can try to steer an agent. Leave the actions on Bitbucket off unless
you need them.

## Privacy

- The plugin has no telemetry: it collects nothing and reports nothing to its authors.
- It connects to the Bitbucket server of each account you add, to the address pictures of people come from, and to your
  Jira site if you configure one and the Jira integration is on.
- When Bitbucket Cloud answers a read by redirecting to another `https` address, the plugin follows it there without
  sending your credentials.
- Pictures in comments load without a click from `bitbucket.org` and `bbuseruploads.s3.amazonaws.com`, where Bitbucket
  Cloud keeps uploaded pictures, or from your own Data Center server. They are requested without your
  credentials. Pictures on any other host are loaded only when you click **Show**, unless you change that in the settings.
- The IDE's own local web server answers links that open a pull request in the IDE, on this computer only.
- Drafts, settings and which files you have marked as viewed are stored on your machine.

## Build

Starting Gradle needs a JDK, version 17 or later. Gradle downloads the rest: the JDK it builds with and the IDE.

```
./gradlew buildPlugin
```

builds the plugin into `build/distributions`. To run the checks:

```
./gradlew check
```

One command builds the plugin and runs the IntelliJ Plugin Verifier against the oldest supported IDE, the latest release
and the latest early access build. It downloads those IDEs the first time:

```
./gradlew buildPlugin verifyPlugin -PverifyAll
```

Leave out `-PverifyAll` to check only the oldest supported IDE.

## Licence

[Apache License 2.0](LICENSE). See also [NOTICE](NOTICE).
