# Quick Start

From installing Ajiu Workbench (阿九工作台) to your first AI conversation.

## System Requirements

- Android 8.0 (API 26) or higher
- arm64-v8a or x86_64 device

## Download & Install

Download from [GitHub Releases](https://github.com/jieapi/aicode/releases/latest). Pick the package that fits your device:

| Package | Best for |
| --- | --- |
| `armsolo` | Real devices (arm64), smallest size |
| `x86solo` | Emulators and Chromebooks (x86_64) |
| `universal` | Both architectures in one package, larger size |

::: warning Pick the right architecture
A mismatched architecture will break the built-in container. If you are not sure, use `universal`.
:::

Tip: you can also tap "Download APK" on the [homepage](/en/), which fetches the latest stable `universal` package through an accelerated mirror (falls back to the GitHub link automatically if the mirror is unavailable).

## 1. First Launch & Onboarding Guide

Open Ajiu Workbench and you will land on the chat home with a fresh empty conversation. Grant storage permission on first use — otherwise the AI cannot access files on your phone.

On first launch, the app automatically starts an interactive spotlight onboarding guide, walking you through the complete flow: "Open sidebar → Enter Settings to configure a vendor and fetch models → Return home to select model → Send first message". In each step, you can tap the highlighted target or the "Next" button on the card to proceed, or tap "Skip" at any time. If you want to review the walkthrough later, you can restart it anytime via "Settings → Re-run onboarding".

## 2. Configure an AI Vendor

Ajiu Workbench does not provide models itself; you need to connect a model service first.

1. Tap the menu button at the top-left of the home page to open the sidebar, then tap "Settings" at the bottom.
2. Go to "AI Config → AI Vendors" and tap the + at the top-right to create one.
3. Fill in four fields:
   - **Name**: an alias, e.g. "OpenAI Official".
   - **Upstream Format**: pick one of `OpenAI` / `Anthropic` / `Gemini`. Third-party relay services usually use `OpenAI`.
   - **API Key**: your key, like `sk-xxx`.
   - **Base URL**: the API root. The official URL is pre-filled once you pick an upstream format; when using a third-party relay, clear the default and enter the relay's address. Note: **do not include `/v1` or anything after it**.

The entry saves automatically — no manual save button.

## 3. Add Models

1. Tap the vendor you just created to open its edit page, then switch to the "Models" tab at the bottom.
2. Two ways to add models:
   - Tap "Fetch Models" to sync the available list from the server and check the ones you want.
   - Tap + at the top-right to type a model name manually (e.g. `gpt-4o`). Use this when a relay doesn't return the full model list.
3. Optional: tap a model row to edit its metadata (context window, pricing, and capability toggles like image input and tool calls).

Models save automatically after being added.

## 4. Select a Model

Back on the chat home, tap the model button in the toolbar above the input box and pick the model you just added. The search box at the top filters models, and models are grouped by vendor.

## 5. Prepare the Execution Environment

Go to "Settings → Runtime → Container & Images". Two choices:

- **Local container** (default): uses the built-in Alpine Linux, nothing to configure.
- **Remote SSH**: use a remote server as the execution backend (see Remote SSH mode in the full documentation).

::: tip Open the terminal once first
The first-time container preparation (extracting the system, installing base tools) only triggers when you enter the **terminal page**. So go to the terminal from the title bar once, complete the initialization menu when prompted, and only then can the AI execute commands reliably.
:::

## 6. Start a Conversation

Type in the input box and hit send. There is no Agent work-mode selector. Local containers and remote SSH remain available as execution environments.

Each conversation processes one request at a time. New messages wait while the AI is generating, running a local command or finishing cleanup after a stop; they do not replace the request already being handled. Queued messages continue when the previous item has finished. If a submission is rejected, its draft is kept so you can send it again when the conversation is idle.

Ordinary tools run automatically, subject to explicit project/global deny rules. Normal CHROOT work runs without a prompt. A native CHROOT tool requests approval when it recognizes a change to an Android host or shared kernel path, or when a specific host path is involved and the action is unclear. Root and Shizuku act directly on the host: confirmed reads are allowed, but changes and operations not confirmed as read-only are subject to approval. In the app, you can **Reject**, **Allow once**, or choose **Always allow in this session**. If the source cannot be verified, the session option is disabled. A CHROOT notification only lets you reject the request or open the app to review it.

Session approvals are held in memory and cleared when the app process restarts. They belong to the requesting chat, tool and execution source; they are not inherited by other chats or subagents. A native host-operation session approval covers later changes and uncertain operations, even with different commands or targets, only in the same execution namespace and with the same source and identity. For CHROOT this includes the workspace, profile, instance, and current Root activation; Root and Shizuku use their own identities. PRoot/SSH command approvals continue to match the exact full command. Source, profile, instance or connection changes require fresh checks; explicit deny rules always take precedence. The `elevate` flag does not replace host-operation approval or actual system authorization.

For complex or high-risk tasks, the AI can submit an independent plan for review. Open the plan, read it, then approve or reject it. Plan approval does not grant tool or system permissions; rejection ends that turn and does not automatically resume queued work. Finish running tasks, queued requests and pending approvals before switching a session's workflow. After a switch, tool permissions are checked against the current workspace and execution source.

Automatic tool approval does not authorize out-of-scope, irreversible, or shared-state operations. Pushing, deleting, and similar actions still require your explicit confirmation for the operation.

### Slash commands

Type `/` in the chat input to choose a built-in command or an enabled skill:

- `/compress` compresses the current conversation's context.
- `/usage` shows today's and total token usage and estimated costs.
- `/init` asks the AI to inspect the current project and create or improve its rules file; optional text can specify the focus.
- `/goal` sets, shows, pauses, resumes or clears a continuing goal.

Leading whitespace is allowed: `  /usage` still opens the usage summary. Commands are recognized in direct or queued user input. Unknown names, file paths such as `/etc/hosts`, and arguments attached to a command that accepts none, such as `/usage now`, are sent to the AI as ordinary text.

Skill and `/init` bodies, automatic goal continuation, background notices, automatically spawned subagent tasks and instructions sent from a subagent card remain ordinary text, even when they start with a registered command name. They do not trigger another local command. Commands submitted while the AI is busy wait in the queue; rejecting a plan does not start that queue automatically.

When you confirm continuing a user command that has not started, the saved command can still run once. Saved automatic requests keep their original text behavior. A request that already started continues from saved history without re-running its original slash command or restoring earlier tool approvals.

## Useful Tips

- The model selected in an empty conversation on the home page becomes the default for new conversations.
- Image recognition, image generation and title summarization can each have a dedicated model (see Default & Dedicated Models in the full documentation).
- The AI records a snapshot before modifying code, so you can roll back safely with one tap (see Checkpoints & Undo in the full documentation).
- Before long-running tasks like compilation, enable background keep-alive in the system permissions to prevent the system from killing the process when switching away.