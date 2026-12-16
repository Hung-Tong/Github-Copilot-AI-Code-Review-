# Copilot AI Code Review

A Jenkins shared library that reviews GitLab merge requests with the GitHub Copilot CLI and posts the results back to the MR.

## Flow

```mermaid
flowchart TD
    A[GitLab MR webhook<br/>or manual MR_IID] --> B[Resolve MR IID]
    B --> C[Fetch MR metadata + diff<br/>glab mr view / diff]
    C --> D[Build prompt<br/>ponytail-review.md + metadata + diff]
    D --> E[Copilot CLI<br/>copilot --model fusion]
    E --> F{Split output on<br/>---INLINE_JSON---}
    F -->|summary| G[Post summary note on MR]
    F -->|JSON findings| H[Fetch diff refs<br/>base / start / head SHA]
    H --> I[Post each finding as an<br/>inline or file-level thread]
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
)
```

The job runs on agents labelled `AICodeReview`, which need `copilot`, `glab`, `gh` and `jq` installed. It uses the Jenkins credentials `gitlab-token` and `github-copilot-token` (or the override).

## Files

- [`vars/aiCodeReview.groovy`](vars/aiCodeReview.groovy): the pipeline step.
- [`resources/prompts/ponytail-review.md`](resources/prompts/ponytail-review.md): the review instructions and output format given to the model.
