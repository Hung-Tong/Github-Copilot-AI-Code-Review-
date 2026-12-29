# Copilot AI Code Review

A Jenkins shared library that reviews GitLab merge requests with the GitHub Copilot CLI and posts the results back to the MR.

## Flow

```mermaid
flowchart TD
    A[MR opened, /ai-code-review comment<br/>or manual MR_IID] --> B[Resolve MR IID]
    B --> C[Fetch MR metadata + diff<br/>glab mr view / diff]
    C --> N[Remove ignorePaths files<br/>from the diff, if set]
    N --> P[Fetch previous review<br/>summary note + posted findings]
    P --> D[Build prompt<br/>ponytail-review.md + metadata<br/>+ posted findings + diff]
    D --> E[Copilot CLI<br/>copilot --model fusion]
    E --> F{Split output on<br/>---INLINE_JSON---}
    F -->|summary| G[Create summary note,<br/>or replace the previous one]
    F -->|JSON findings| H[Fetch diff refs<br/>base / start / head SHA]
    H --> I[Post each new finding as an<br/>inline or file-level thread]
    E -. any stage fails .-> X[Post failure note<br/>with Jenkins build link]
```

## Usage

In a project's `Jenkinsfile`:

```groovy
@Library('<this-library>') _

aiCodeReview(
    gitlabProjectPath: 'group/project',
    projectId: '12345',
    // copilotCredentialId: 'github-copilot-token' // optional override
    // ignorePaths: ['package-lock.json', 'Pods/', '*.min.js'] // optional, see below
)
```

The job runs on agents labelled `AICodeReview`, which need `copilot`, `glab`, `gh` and `jq` installed. It uses the Jenkins credentials `gitlab-token` and `github-copilot-token` (or the override).

## Ignore files and folders

`ignorePaths` lists files and folders to leave out of the review. Use it for generated files, or when a merge request is too large for the model. Without it, the whole diff is reviewed.

The patterns work as in `.gitignore`:

- `package-lock.json`: this file name in any folder
- `Pods/`: this folder at any level, with everything in it
- `/docs/api/`: only this folder from the repository root
- `*.min.js`: every file with this ending

The Jenkins log lists the ignored files.

## Review again with a comment

Comment `/ai-code-review` on the merge request. The run replaces the summary note with the new result, keeps every existing thread and its replies, and adds threads only for new findings. New pushes do not start a review.

Anyone who can comment on the merge request can start a review.

## Files

- [`vars/aiCodeReview.groovy`](vars/aiCodeReview.groovy): the pipeline step.
- [`resources/prompts/ponytail-review.md`](resources/prompts/ponytail-review.md): the review instructions and output format given to the model.
- [`resources/scripts/filter-diff.awk`](resources/scripts/filter-diff.awk): removes the ignored files from the diff.
