# Memory in Joyride Community

Memory starts off. Under **⋯ → Memory** you can enable it, check local usage, change the storage budget or erase saved data. With memory on, **Start fresh once** skips reading and writing task memory for that call. A fresh call still shares your screen and microphone.

## What is saved

Skydive can supply tasks, task files, conversation history, summaries and actions. The Android client keeps encrypted records in its private no-backup directory using Android Keystore. Some bookkeeping, such as usage counts, and a short list of session times and outcomes are separate. Clearing recent sessions does not erase task memory. Disabling memory keeps it on the device. Signing out clears it.

## What goes to Skydive

A regular call with memory on sends the saved snapshot or its most recent portion. Skydive can request all eligible older history. A new-call note asks the assistant to wait for instructions. Always supervise actions. A receipt confirms an acknowledged revision and cannot guarantee that the assistant recalls a specific detail.

## How it works

The client validates updates, tracks revision numbers and journals edits. Large histories use encrypted pages. The initial offer includes recent items, tasks and files. Older items can transfer as compressed pages. Previous history stays available while new changes arrive.

The default local budget is 256 MiB of logical data. Encrypted files, indexes and temporary writes require additional space. History allows up to 1,048,576 items. Task and file counts each have an 8,192-record limit and share a startup size budget of 5,888 KiB. Server limits may be lower. A rejected update can end a call. Try **Start fresh once** to continue without erasing prior memory.
