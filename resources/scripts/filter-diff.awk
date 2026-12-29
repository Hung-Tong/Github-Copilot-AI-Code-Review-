# Reads `glab mr diff` output.
# Without `ignored`: prints the path of every changed file.
# With `ignored` (a file of paths, one per line): prints the diff without those files.

BEGIN { if (ignored != "") while ((getline p < ignored) > 0) drop[p] = 1 }

# The line counts of a hunk tell a file header from a changed line that looks like one ("--- text").
old_left > 0 || new_left > 0 {
    c = substr($0, 1, 1)
    if (c != "+" && c != "\\") old_left--
    if (c != "-" && c != "\\") new_left--
    if (ignored != "" && !(path in drop)) print
    next
}
/^--- / { old_header = $0; next }
old_header != "" && /^\+\+\+ / {
    path = substr($0, 5)
    if (ignored == "") print path
    else if (!(path in drop)) print old_header "\n" $0
    old_header = ""
    next
}
/^@@ / {
    split($2, o, ","); split($3, w, ",")
    old_left = ($2 ~ /,/) ? o[2] + 0 : 1
    new_left = ($3 ~ /,/) ? w[2] + 0 : 1
}
ignored != "" && !(path in drop) { print }
