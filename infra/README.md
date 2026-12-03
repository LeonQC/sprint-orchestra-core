# AWS infrastructure

Everything needed to run Sprint Orchestra on AWS: EKS on Fargate behind a public ALB, with RDS,
Amazon OpenSearch and ElastiCache. Not run against a real account yet: every file passes
`terraform validate`, kubeconform, shellcheck and actionlint, and items that can only be checked on
a real account are marked **[check]** in the files. The reasoning behind each choice is in the
deployment guide (`AWS_DEPLOYMENT_EKS.md`, outside this repo).

This is mostly the backend. The frontend (sprint-orchestra-studio) is served by AWS Amplify at
`https://app.<domain>`: the Amplify app, its domain and the role the studio repo deploys with are in
the base stack here (`infra/base/frontend.tf`), so they stay up through `down`. Deploying the page,
and the rest of its setup, is in [sprint-orchestra-studio's docs/DEPLOYMENT.md](https://github.com/michael23fire/sprint-orchestra-studio/blob/master/docs/DEPLOYMENT.md).

| Where | What | Changes |
|---|---|---|
| `scripts/aws/bootstrap_state.sh` | The S3 bucket that holds Terraform state (versioned, encrypted, HTTPS only) | Once per account |
| `infra/base/` | ECR, secrets (empty), attachments bucket, log group, certificate, GitHub OIDC roles, budget, alerts SNS topic | Once; kept by `down` |
| `infra/runtime/` | VPC, NAT, endpoints, EKS + Fargate, IRSA roles, RDS, OpenSearch, ElastiCache, WAF | Created by `up`, destroyed by `down` |
| `infra/db/` | One-time SQL for a new, empty RDS instance | Run by `up` when there's no snapshot |
| `deploy/k8s/aws/` | The app: services, Kafka, LiteLLM, ExternalSecrets, HPAs, Ingress | Every deploy |
| `deploy/k8s/monitoring/` | Prometheus (+ Alertmanager sidecar that emails alerts via SNS), Grafana, Phoenix, redis-exporter | `up` |
| `scripts/aws/` | `up`, `down`, `pause`, `resume`, `apply_app`, `dns`, ... | |
| `.github/workflows/` | `infra.yml` (button: up/pause/resume/down), `deploy.yml` (by hand), `still-running.yml` (fails every night while an environment exists, so GitHub emails you) | |

Each stack has its own state file in the bucket (`base/terraform.tfstate`,
`runtime/terraform.tfstate`), so destroying the runtime stack never touches the base stack.

## Where deploys run: your own fork

Code changes go to the shared repo through pull requests as usual. Deploys run only in your own
GitHub fork, with your fork's variables and secrets and your AWS account:

```
feature branch ──PR──> shared repo master        CI only; no AWS variables there, so every
                                                  AWS workflow skips (green)
        └── push ──> your fork (feat/* or master) CI, then Run workflow by hand ──> your AWS
```

- The AWS roles trust only `repo:<github_owner>/<repo>` (your fork, from `github_owner` in
  `infra/base/terraform.tfvars`). The shared repo, or anyone else's fork, can't use them even if it
  has the same workflow files.
- All the GitHub variables and the one secret below are set **in your fork only**.
- After a pull request is merged into the shared repo, bring your fork's `master` up to date
  (GitHub: your fork -> **Sync fork**, or `git pull upstream master && git push origin master`),
  then deploy `master` from your fork.
- To try a branch before its pull request is merged, push it to your fork as `feat/<name>` and
  deploy that branch. The roles accept only `master` and `feat/*`.
- Nothing deploys on a push or a merge, in any repo. Every deploy is a Run workflow click.

## First time (once per AWS account)

Laptop tools: `brew install awscli kubectl helm jq gettext hashicorp/tap/terraform` (Terraform
from HashiCorp's own tap: Homebrew's `terraform` stopped at 1.5.7, and these stacks need 1.10+).
AWS CLI 2.32 or newer, for `aws login`.

Your own login is an IAM user with console access and MFA. (Not IAM Identity Center: it needs AWS
Organizations, which this single-account setup doesn't use.) The CLI uses that console sign-in
through `aws login` (short-lived keys, no access key stored on the laptop):

```bash
aws login --profile orchestra      # opens the browser; sign in as the IAM user
export AWS_PROFILE=orchestra       # put this in ~/.zshrc
aws sts get-caller-identity        # arn:aws:iam::<account>:user/<you>
```

1. **State bucket:** `scripts/aws/bootstrap_state.sh`
2. **Base stack.** Inputs from the laptop, outputs to GitHub: it creates the roles GitHub signs in
   with (two for this repo, one for the studio repo), so it can't run on GitHub itself; its outputs
   `github_deploy_role_arn` and `github_infra_role_arn` are what you paste into GitHub in step 4. Copy
   `infra/base/terraform.tfvars.example` to `terraform.tfvars`, fill it in, then

   ```bash
   source scripts/aws/common.sh && tf_init base
   terraform -chdir=infra/base apply
   terraform -chdir=infra/base output acm_validation   # add as CNAME in Cloudflare, DNS only
   ```

   The first apply ends with two errors, on the ECR pull-through cache rules (`SecretNotFoundException`):
   AWS won't create a rule while its login secret is still empty. Everything else is created. Put the
   Docker Hub and GitHub logins in (step 3, last two commands), then run the apply again to add the
   two rules.

   The same apply creates the `orchestra-alerts` SNS topic that Prometheus alerts are emailed
   through, subscribed to `alert_email`. SNS emails that address a confirmation link once; with the
   placeholder default (`oncall@example.com`) nothing is delivered, so set a real one to get alerts.

   The same apply creates the frontend's Amplify app. Its two DNS records
   (`amplify_dns_records`) and the studio repo's GitHub variables
   (`github_frontend_deploy_role_arn`, `amplify_app_id`) are set up as in studio's
   `docs/DEPLOYMENT.md`, "First-time setup".

3. **Secret values** (Terraform made the secrets empty, so no value is in its state):

   ```bash
   aws secretsmanager put-secret-value --secret-id orchestra/app --secret-string file:///tmp/app.json
   aws secretsmanager put-secret-value --secret-id orchestra/llm-providers \
     --secret-string '{"OPENAI_API_KEY":"...","GEMINI_API_KEY":"..."}'
   aws secretsmanager put-secret-value --secret-id ecr-pullthroughcache/docker-hub \
     --secret-string '{"username":"...","accessToken":"<Docker Hub access token>"}'
   aws secretsmanager put-secret-value --secret-id ecr-pullthroughcache/ghcr \
     --secret-string '{"username":"...","accessToken":"<GitHub token with read:packages>"}'
   rm /tmp/app.json
   ```

   The GitHub token must be a classic one with only `read:packages` (ECR doesn't take fine-grained
   tokens). Once the two rules exist, check both logins; each should print `True`:

   ```bash
   aws ecr validate-pull-through-cache-rule --ecr-repository-prefix docker-hub --query isValid
   aws ecr validate-pull-through-cache-rule --ecr-repository-prefix ghcr --query isValid
   ```

   Keys in `orchestra/app` (build the JSON with `jq`, as in the guide, section 1):

   | Key | Used by |
   |---|---|
   | `APP_JWT_PRIVATE_KEY` | jira-backend (`openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048`) |
   | `INTERNAL_SERVICE_TOKEN` | all three services (`openssl rand -base64 48`) |
   | `APP_AUTH_DEMO_PASSWORD` | jira-backend; 12+ characters |
   | `DB_APP_PASSWORD`, `DB_RAG_PASSWORD`, `DB_LITELLM_PASSWORD` | the database roles `poc`, `rag`, `litellm` (`openssl rand -hex 24`: URL-safe) |
   | `LITELLM_MASTER_KEY`, `LITELLM_AI_SERVICE_KEY`, `LITELLM_VEC_SERVICE_KEY` | LiteLLM and its two callers (`sk-$(openssl rand -hex 24)`) |
   | `AI_LANGFUSE_PUBLIC_KEY`, `AI_LANGFUSE_SECRET_KEY` | ai-service |
   | `GF_SECURITY_ADMIN_PASSWORD` | Grafana |

   Only passwords are stored, never URLs: the RDS address comes from the `aws-endpoints`
   ConfigMap, so a new environment never needs a secret edited. **Every key must exist**, even
   unused ones (`"AI_LANGFUSE_PUBLIC_KEY": ""` is fine): an ExternalSecret that names a missing key
   creates no Kubernetes Secret at all, and the pod waits for it forever.

   Changing a value later: External Secrets re-reads Secrets Manager every hour (`refreshInterval:
   1h`), and a pod reads its environment only when it starts. To use a new value right away:
   ```bash
   kubectl annotate externalsecret jira-backend -n orchestra force-sync="$(date +%s)" --overwrite
   kubectl rollout restart deployment/jira-backend -n orchestra
   ```
   A database password must also be changed on the role itself (`ALTER ROLE`), not only in the secret.

4. **GitHub** (your fork, not the shared repo): Settings -> Secrets and variables -> Actions. After this, every `up`,
   deploy and `down` runs on GitHub; the laptop isn't needed again.

   | Name | Kind | Value | Where it comes from |
   |---|---|---|---|
   | `AWS_DEPLOY_ROLE_ARN` | Variable | `arn:aws:iam::<account>:role/github-deploy` | `terraform -chdir=infra/base output github_deploy_role_arn` (step 2) |
   | `AWS_INFRA_ROLE_ARN` | Variable | `arn:aws:iam::<account>:role/github-infra` | `terraform -chdir=infra/base output github_infra_role_arn` |
   | `AWS_ADMIN_PRINCIPAL_ARN` | Variable | your IAM user, so your own kubectl works | `aws sts get-caller-identity --query Arn --output text` (`arn:aws:iam::<account>:user/<you>`) |
   | `API_DOMAIN` | Variable | `api.<your domain>`, e.g. `api.orchestra-demo.dev` | the domain bought on Cloudflare |
   | `FRONTEND_ORIGIN` | Variable | `https://app.<domain>` | The frontend's address (studio repo, `docs/DEPLOYMENT.md`); exact, no trailing slash |
   | `CLOUDFLARE_ZONE_ID` | Variable | 32 hex characters | Cloudflare -> your domain -> Overview, right column |
   | `CLOUDFLARE_API_TOKEN` | **Secret** | can edit DNS in that one zone | Cloudflare -> My Profile -> API Tokens -> "Edit zone DNS" |

   Variables, not Secrets, for everything but the Cloudflare token: none of them grants access on
   its own (an ARN is only a name; the role's trust policy decides who may use it), and
   `deploy.yml` checks `vars.AWS_DEPLOY_ROLE_ARN` in a job `if:`, where GitHub doesn't allow
   secrets. Secrets are also masked in logs, which would hide the account id in every line.

5. **GitHub settings** (your fork, once; nothing here is in a file, it's all clicks):
   1. **Actions** tab -> "I understand my workflows, go ahead and enable them" (forks start with
      Actions off).
   2. **Settings -> Actions -> General**:
      - "Fork pull request workflows from outside collaborators": **Require approval for all
        outside collaborators**, so a stranger's pull request runs nothing until you allow it.
      - "Workflow permissions": **Read repository contents and packages permissions**.
   3. **Settings -> Environments -> New environment** `aws-infra` -> Configure:
      - **Required reviewers**: tick it, add yourself, Save protection rules. Every `infra` run
        then waits for your Approve; only a job that waited there can use the `github-infra` role.
      - **Deployment branches and tags**: Selected branches and tags -> add `master` and `feat/*`.
   4. Put `.github/workflows/deploy.yml` and `infra.yml` on your fork's `master` (push, or Sync
      fork after the shared repo has them). GitHub shows the Run workflow button only for
      workflows on the default branch.

   Until `AWS_DEPLOY_ROLE_ARN` exists, `deploy.yml` and `still-running.yml` skip themselves.

Steps 1-3 run on your laptop, once. Step 2's inputs (`infra/base/terraform.tfvars`: domain, GitHub
user name, budget email) aren't secrets and stay on the laptop; its outputs go to GitHub (step 4).

Running `up`/`down` from the laptop instead of GitHub also works: copy
`infra/runtime/terraform.tfvars.example` to `terraform.tfvars` (the same three ARNs as above).
Not needed if you use the GitHub button.

### What GitHub may do

- `github-deploy` (any push to `master` / `feat/*`): push the three images, `kubectl` through its EKS
  access entry, look up the ALB. No Terraform state, no AWS resources.
- `github-infra` (only the `aws-infra` environment, after your approval): the runtime stack's
  services in us-east-1, IAM roles and policies named `orchestra-*` (attaching only the three
  policies the stack uses), the runtime state file. It can't touch the base stack or its state.
  Known gap: it may write inline policies on `orchestra-*` roles, so a malicious workflow run could
  still widen one of them; the approval step on `aws-infra` is what guards that.

## Every session

| Do | GitHub (normal way) | Laptop (alternative) |
|---|---|---|
| Create (~20-30 min) and deploy that branch | Actions -> infra -> Run workflow -> `up` -> approve | `API_DOMAIN=... FRONTEND_ORIGIN=... scripts/aws/up.sh` |
| Deploy a commit (after its CI passed) | Actions -> deploy -> Run workflow -> pick `master` or a `feat/*` branch | `scripts/aws/apply_app.sh <sha>` then `scripts/aws/dns.sh point` |
| Overnight | infra -> `pause` / `resume` | `scripts/aws/pause.sh` / `resume.sh` |
| Done for days | infra -> `down` (RDS snapshot first) | `scripts/aws/down.sh` |

How the two workflows relate: `infra` only ever starts when you press it. `deploy` starts only when
you press it, or as the last step of `infra up` (never after `pause`, `resume` or `down`); a push
or a merge never deploys. When no environment exists, or it is paused, `deploy`
skips itself; a commit already in ECR is deployed without building it again. The
`infra` job and the `deploy` job share one concurrency group, so they never change the environment
at the same time; one waits for the other. GitHub keeps only one waiting run per group, so if a
third one queues up, the older waiting one is cancelled (re-run it from the Actions page).

Where the data comes from: every `down` makes RDS take a final snapshot before it is deleted
(`orchestra-final-<date>`, kept by AWS separately from the instance; `down` keeps the newest 3).
The next `up` restores the newest one, so issues, vectors and LiteLLM's spend come back. Phoenix's
traces are not kept: on AWS they live on the Phoenix pod's own disk, for the length of a session. Only the very first `up` finds no snapshot: it creates an empty database
(`scripts/aws/db_setup.sh`: roles, databases, pgvector, the rag schema) with no demo workspace yet.

Every deploy also (scripts/aws/apply_app.sh, after the pods are up):
- registers the two LiteLLM virtual keys from the values in Secrets Manager (creates or updates;
  a new database or a rotated key needs nothing by hand);
- on the first deploy after `up`, rebuilds OpenSearch from Postgres (OpenSearch is never kept).

Check after a deploy: the guide's section 7, or in short:

```bash
kubectl get pods -A                      # everything Running
kubectl get externalsecrets -A           # every one SecretSynced
curl -s https://$API_DOMAIN/api/auth/config
```

## Removing everything

**Not for breaks between demos.** Between sessions, `down` (or `pause` overnight) is all you need:
it removes everything that bills by the hour, and the next `up` brings it all back with the data
(RDS snapshot). What `down` leaves is the base stack: a few dollars a month (4 secrets at $0.40,
image storage at $0.10/GB, the RDS snapshots, the domain). The steps below are only for
leaving AWS for good.

1. `scripts/aws/down.sh`
2. `terraform -chdir=infra/base destroy` (repositories and the attachments bucket are deleted with
   their contents; the secrets can be restored for 7 days; the frontend's Amplify app goes too, so
   `app.<domain>` stops working: remove its two Cloudflare records)
3. Delete what no Terraform stack owns: in the ECR console, the `docker-hub/...` and `ghcr/...`
   repositories the pull-through cache created; and the RDS snapshots `down` took (AWS made them
   while deleting the instance, so they outlive both stacks and keep billing per GB):

   ```bash
   for s in $(aws rds describe-db-snapshots --db-instance-identifier orchestra --snapshot-type manual \
                --query 'DBSnapshots[].DBSnapshotIdentifier' --output text); do
     aws rds delete-db-snapshot --db-snapshot-identifier "$s"
   done
   ```
4. Last, the state bucket: S3 console -> `orchestra-tfstate-<account>` -> **Empty** (removes every
   old version too) -> **Delete**. Never before step 2: without the state, Terraform no longer knows
   what it created.

The state bucket itself costs nothing worth noticing (a few KB; S3 is $0.023 per GB-month), so
there's no reason to delete it between sessions.
