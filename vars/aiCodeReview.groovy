def call(Map config = [:]) {
    // Required params
    def gitlabProjectPath = config.gitlabProjectPath
        ?: error("'gitlabProjectPath' is required")
    def projectId = config.projectId
        ?: error("'projectId' is required")

    // Credential ID for Copilot token — default to org-wide, override per project
    def copilotCredentialId = config.copilotCredentialId ?: 'github-copilot-token'

    // Files and folders to leave out of the review, as .gitignore patterns
    def ignorePaths = config.ignorePaths ?: []

    pipeline {
        agent { label 'AICodeReview' }

        environment {
            GLAB_TOKEN           = credentials('gitlab-token')
            COPILOT_GITHUB_TOKEN = credentials("${copilotCredentialId}")
            GITLAB_HOST          = 'https://gitlab.com'
            GITLAB_PROJECT_PATH  = "${gitlabProjectPath}"
            GITLAB_PROJECT_ID    = "${projectId}"
        }

        options {
            // Two runs on one MR would both post the same findings.
            disableConcurrentBuilds()
        }

        parameters {
            string(name: 'MR_IID', defaultValue: '', description: 'MR IID to review')
        }

        stages {
            stage('Verify Tools') {
                steps {
                    sh '''
                        copilot --version
                        glab --version
                    '''
                }
            }

            stage('Authenticate') {
                steps {
                    sh '''
                        glab auth login \
                            --hostname "${GITLAB_HOST}" \
                            --token    "${GLAB_TOKEN}"
                            
                        echo "${COPILOT_GITHUB_TOKEN}" | gh auth login --with-token
                    '''
                }
            }

            stage('Resolve MR') {
                steps {
                    script {
                        def mrIid = params.MR_IID?.trim() ?: env.gitlabMergeRequestIid ?: ''
                        if (!mrIid) {
                            error("Could not determine MR IID. Pass MR_IID parameter or trigger via GitLab webhook.")
                        }
                        env.MR_IID = mrIid
                    }
                }
            }

            stage('Fetch MR Data') {
                steps {
                    sh '''
                        glab mr view "${MR_IID}" --repo "${GITLAB_PROJECT_PATH}" > mr_meta.txt
                        glab mr diff "${MR_IID}" --repo "${GITLAB_PROJECT_PATH}" > mr_diff.txt
                    '''
                }
            }

            stage('Ignore Paths') {
                when { expression { ignorePaths.size() > 0 } }
                steps {
                    writeFile file: 'ignore_patterns.txt', text: ignorePaths.join('\n') + '\n'
                    writeFile file: 'filter-diff.awk', text: libraryResource('scripts/filter-diff.awk')
                    sh '''
                        awk -f filter-diff.awk mr_diff.txt > changed_files.txt

                        # Git does the matching, in an empty repository so that only our patterns apply.
                        git init --quiet ignore_repo
                        STATUS=0
                        git -C ignore_repo -c core.quotePath=false -c core.excludesFile="${PWD}/ignore_patterns.txt" \
                            check-ignore --no-index --stdin < changed_files.txt > ignored_files.txt || STATUS=$?
                        rm -rf ignore_repo
                        # 1 means that nothing matched.
                        [ "$STATUS" -le 1 ] || exit "$STATUS"

                        if [ -s ignored_files.txt ]; then
                            awk -v ignored=ignored_files.txt -f filter-diff.awk mr_diff.txt > filtered_diff.txt
                            mv filtered_diff.txt mr_diff.txt
                        fi
                        echo "Ignored $(wc -l < ignored_files.txt) of $(wc -l < changed_files.txt) changed files:"
                        cat ignored_files.txt
                    '''
                }
            }

            // On a re-review, finds the summary to replace and the findings that must not be posted twice.
            stage('Fetch Previous Review') {
                steps {
                    sh '''
                        API="${GITLAB_HOST}/api/v4"
                        curl --silent --show-error --fail --header "PRIVATE-TOKEN: ${GLAB_TOKEN}" "${API}/user" > bot_user.json

                        : > mr_notes.txt
                        PAGE=1
                        while [ -n "$PAGE" ]; do
                            curl --silent --show-error --fail --dump-header notes_headers.txt \
                                --header "PRIVATE-TOKEN: ${GLAB_TOKEN}" \
                                "${API}/projects/${GITLAB_PROJECT_ID}/merge_requests/${MR_IID}/notes?per_page=100&page=${PAGE}" > notes_page.json
                            cat notes_page.json >> mr_notes.txt
                            PAGE=$(tr -d '\\r' < notes_headers.txt | awk 'tolower($1) == "x-next-page:" {print $2}')
                        done

                        # Only this pipeline's own comments: written by the token's user and in its format.
                        jq -s --slurpfile me bot_user.json 'add // [] | map(select(.author.id == $me[0].id))' mr_notes.txt > bot_notes.json
                        jq -r 'map(select(.body | startswith("## 🤖 Copilot AI Code Review"))) | max_by(.id) | .id // empty' bot_notes.json > summary_note_id.txt
                        jq 'map(select(.type == "DiffNote" and (.body | startswith("[must-fix]") or startswith("[should-fix]") or startswith("[nice-to-have]")))
                                | {path: .position.new_path, line: .position.new_line, resolved, body})' bot_notes.json > previous_findings.json

                        echo "Previous summary note: $(cat summary_note_id.txt)"
                        echo "Previous findings: $(jq length previous_findings.json)"
                    '''
                }
            }

            stage('AI Code Review') {
                steps {
                    writeFile file: 'ponytail-skill.md', text: libraryResource('prompts/ponytail-review.md')
                    sh '''
                        PONYTAIL_SKILL=$(cat ponytail-skill.md)
                        MR_META=$(cat mr_meta.txt)
                        MR_DIFF=$(cat mr_diff.txt)
                        PREVIOUS_FINDINGS=$(cat previous_findings.json)

                        PROMPT="${PONYTAIL_SKILL}

Here is the merge request metadata:
${MR_META}

Here are the findings already posted on this merge request:
${PREVIOUS_FINDINGS}

Here is the diff:
${MR_DIFF}"

                        if [ -s ignored_files.txt ] && [ ! -s mr_diff.txt ]; then
                            printf '**Verdict:** No files to review. All changed files are in `ignorePaths`.\\n---INLINE_JSON---\\n[]\\n' > review_raw.txt
                        else
                            copilot --model fusion --prompt "$PROMPT" --silent > review_raw.txt
                        fi

                        # Split on ---INLINE_JSON--- delimiter
                        awk '/^---INLINE_JSON---$/{found=1; next} !found{print}' review_raw.txt > review.txt
                        awk '/^---INLINE_JSON---$/{found=1; next} found{print}' review_raw.txt > review_inline.json

                        # An empty answer must not replace the previous summary.
                        grep -q '[^[:space:]]' review.txt || { echo "ERROR: Copilot returned no review"; exit 1; }

                        echo "=== Summary Review ==="
                        cat review.txt
                        echo "=== Inline Comments JSON ==="
                        cat review_inline.json
                    '''
                }
            }

            stage('Post Comment') {
                steps {
                    sh '''
                        INLINE_COUNT=$(jq \'length\' review_inline.json 2>/dev/null || echo 0)

                        {
                          printf \'## 🤖 Copilot AI Code Review\n\n\'
                          printf \'_Automated review by GitHub Copilot via Jenkins._\n\n---\n\'
                          cat review.txt
                          printf "\n\n---\n_New review threads: ${INLINE_COUNT}_ | _Last review: $(date -u '+%Y-%m-%d %H:%M UTC')_ | _Re-run: comment \\`/ai-code-review\\` on this merge request._\n"
                        } > comment.txt

                        # Replace the summary of the previous review; the first review creates it.
                        NOTES_URL="${GITLAB_HOST}/api/v4/projects/${GITLAB_PROJECT_ID}/merge_requests/${MR_IID}/notes"
                        NOTE_ID=$(cat summary_note_id.txt)
                        METHOD=POST
                        if [ -n "$NOTE_ID" ]; then
                            METHOD=PUT
                            NOTES_URL="${NOTES_URL}/${NOTE_ID}"
                        fi
                        jq -n --rawfile body comment.txt '{body: $body}' > comment.json
                        curl --silent --show-error --fail --output /dev/null --request "$METHOD" \
                            --header "PRIVATE-TOKEN: ${GLAB_TOKEN}" \
                            --header "Content-Type: application/json" \
                            --data @comment.json \
                            "$NOTES_URL"
                        echo "Summary posted ($METHOD)"
                    '''
                }
            }

            stage('Fetch Diff Refs') {
                steps {
                    sh '''
                        DIFF_REFS=$(curl --silent --fail \
                            --header "PRIVATE-TOKEN: ${GLAB_TOKEN}" \
                            "${GITLAB_HOST}/api/v4/projects/${GITLAB_PROJECT_ID}/merge_requests/${MR_IID}" \
                            | jq -r '.diff_refs')

                        echo "$DIFF_REFS" | jq -r '.base_sha'  > base_sha.txt
                        echo "$DIFF_REFS" | jq -r '.start_sha' > start_sha.txt
                        echo "$DIFF_REFS" | jq -r '.head_sha'  > head_sha.txt

                        echo "base_sha  : $(cat base_sha.txt)"
                        echo "start_sha : $(cat start_sha.txt)"
                        echo "head_sha  : $(cat head_sha.txt)"
                    '''
                }
            }

            stage('Post Inline Comments') {
                steps {
                    sh '''
                        BASE_SHA=$(cat base_sha.txt)
                        START_SHA=$(cat start_sha.txt)
                        HEAD_SHA=$(cat head_sha.txt)

                        # Validate inline JSON is a non-empty array before iterating
                        COUNT=$(jq \'length\' review_inline.json 2>/dev/null || echo 0)
                        echo "Review threads to post: $COUNT"

                        i=0
                        while [ "$i" -lt "$COUNT" ]; do
                            NEW_PATH=$(jq -r --argjson i "$i" '.[$i].new_path' review_inline.json)
                            OLD_PATH=$(jq -r --argjson i "$i" '.[$i].old_path // .[$i].new_path' review_inline.json)
                            NEW_LINE=$(jq -r --argjson i "$i" '.[$i].new_line' review_inline.json)
                            POSITION_TYPE=text
                            if [ "$NEW_LINE" = "null" ]; then
                                POSITION_TYPE=file
                            fi
                            BODY=$(jq -r --argjson i "$i" '.[$i].body' review_inline.json)
                            SEVERITY=$(jq -r --argjson i "$i" '.[$i].severity // "should-fix"' review_inline.json)
                            # Remove priority headings so the pipeline's severity prefix is not duplicated.
                            BODY=$(echo "$BODY" | sed -E 's/^\\*\\*[^*]*(Must fix|Should fix|Nice to have)[[:space:]]*-[[:space:]]*/**/; s/^(Must fix|Should fix|Nice to have|must-fix|should-fix|nice-to-have|Issue|Suggestion|issue|suggestion):[[:space:]]*//')
                            case "$SEVERITY" in
                                must-fix) SEVERITY_ICON="🛑" ;;
                                should-fix) SEVERITY_ICON="⚠️" ;;
                                nice-to-have) SEVERITY_ICON="💡" ;;
                                *) SEVERITY_ICON="" ;;
                            esac

                            PAYLOAD=$(jq -n \
                                --arg body "[$SEVERITY] $SEVERITY_ICON $BODY" \
                                --arg position_type "$POSITION_TYPE" \
                                --arg new_path "$NEW_PATH" \
                                --arg old_path "$OLD_PATH" \
                                --argjson new_line "$NEW_LINE" \
                                --arg base_sha "$BASE_SHA" \
                                --arg start_sha "$START_SHA" \
                                --arg head_sha "$HEAD_SHA" \
                                \'{body: $body, position: ({position_type: $position_type, new_path: $new_path, old_path: $old_path, base_sha: $base_sha, start_sha: $start_sha, head_sha: $head_sha} + (if $position_type == "text" then {new_line: $new_line} else {} end))}\')

                            HTTP_CODE=$(curl --silent --output /dev/null --write-out "%{http_code}" \
                                --header "PRIVATE-TOKEN: ${GLAB_TOKEN}" \
                                --header "Content-Type: application/json" \
                                --data "$PAYLOAD" \
                                "${GITLAB_HOST}/api/v4/projects/${GITLAB_PROJECT_ID}/merge_requests/${MR_IID}/discussions")

                            if [ "$HTTP_CODE" -ge 200 ] && [ "$HTTP_CODE" -lt 300 ]; then
                                echo "Posted $POSITION_TYPE review thread $((i+1))/$COUNT on ${NEW_PATH} (HTTP $HTTP_CODE)"
                            else
                                echo "ERROR: Failed to post $POSITION_TYPE review thread $((i+1))/$COUNT on ${NEW_PATH} (HTTP $HTTP_CODE)"
                                exit 1
                            fi

                            i=$((i+1))
                        done
                    '''
                }
            }
        }

        post {
            failure {
                sh """
                    printf '## 🤖 Copilot Review — Failed\n\nCheck [Jenkins build](${env.BUILD_URL}).\n' > fail_comment.txt
                    glab mr note "${env.MR_IID}" \
                        --repo "${env.GITLAB_PROJECT_PATH}" \
                        --message "\$(cat fail_comment.txt)" || true
                """
            }
            always {
                sh 'rm -f ponytail-skill.md mr_meta.txt mr_diff.txt ignore_patterns.txt filter-diff.awk changed_files.txt ignored_files.txt review_raw.txt review.txt review_inline.json base_sha.txt start_sha.txt head_sha.txt comment.txt fail_comment.txt comment.json bot_user.json mr_notes.txt notes_headers.txt notes_page.json bot_notes.json summary_note_id.txt previous_findings.json || true'
                cleanWs()
            }
        }
    }
}
