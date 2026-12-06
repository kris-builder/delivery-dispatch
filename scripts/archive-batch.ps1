<#
.SYNOPSIS
Deterministic post-merge cleanup for a merged Batch PR:
syncs main, archives merged tickets, removes retired worktrees/branches, and commits cleanup.
#>
param(
    [Parameter(Mandatory = $true)]
    [int]$PrNumber,
    [Parameter(Mandatory = $true)]
    [string]$MergeCommit,
    [string[]]$TicketMoves = @(),   # Format: "tickets/active/...=>.archive/tickets/..."
    [string[]]$Worktrees = @(),
    [string[]]$Branches = @(),
    [switch]$PushMain
)

$ErrorActionPreference = 'Continue'
git checkout main 2>$null | Out-Null
git pull --ff-only origin main
if ($LASTEXITCODE -ne 0) { throw "Failed to pull origin/main" }

foreach ($pair in $TicketMoves) {
    $parts = $pair -split '=>'
    if ($parts.Count -ne 2) { throw "Invalid TicketMoves entry: $pair" }
    $src = $parts[0].Trim()
    $dst = $parts[1].Trim()
    if (Test-Path $src) {
        $dstDir = Split-Path -Parent $dst
        if ($dstDir) { New-Item -ItemType Directory -Force -Path $dstDir | Out-Null }
        git mv $src $dst
        if ($LASTEXITCODE -ne 0) { throw "Failed to move $src -> $dst" }
        $content = Get-Content -Raw -Encoding UTF8 $dst
        $updated = $content -replace '\*\*状态\*\*\s+`[^`]+`.*', "**状态** ``merged``（PR #$PrNumber · Merge Commit ``$MergeCommit``）"
        Set-Content -Path $dst -Value $updated -Encoding UTF8 -NoNewline
        git add -f $dst
        if ($LASTEXITCODE -ne 0) { throw "Failed to stage $dst" }
    }
}

foreach ($wt in $Worktrees) {
    if ($wt -and (Test-Path $wt)) {
        git worktree remove --force $wt 2>$null
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "Could not remove worktree '$wt' (may be held open by an idle process); skipping."
        }
    }
}
git worktree prune 2>$null | Out-Null

foreach ($br in $Branches) {
    if ($br) {
        git show-ref --verify --quiet "refs/heads/$br"
        if ($LASTEXITCODE -eq 0) {
            git branch -D $br 2>$null | Out-Null
            if ($LASTEXITCODE -ne 0) {
                Write-Warning "Could not delete branch '$br' (still checked out in a locked worktree); skipping."
            }
        }
    }
}

git add -A scripts/archive-batch.ps1 2>$null | Out-Null

$staged = git diff --cached --name-only
if ($staged) {
    git commit -m "chore(batch): archive merged tickets for PR #$PrNumber"
    if ($LASTEXITCODE -ne 0) { throw "Failed to commit archived batch" }
    if ($PushMain) {
        git push origin main
        if ($LASTEXITCODE -ne 0) { throw "Failed to push main" }
    }
}

git status --short
