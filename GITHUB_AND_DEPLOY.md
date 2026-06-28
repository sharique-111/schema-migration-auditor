# Deploying Schema Migration Auditor
## GitHub Upload + Live Deployment on Render.com

---

## Part 1 — Upload to GitHub

### Why these steps in this order
Git needs to know who you are before it can push. We configure that first,
then prepare the project, then connect to GitHub.

---

### Step 1 — Install Git (skip if already installed)

**Check if already installed:**
```bash
git --version
# If you see "git version 2.x.x" → already installed, skip to Step 2
```

**Install:**
- Windows: https://git-scm.com/download/win → run the installer, accept all defaults
- Mac: `xcode-select --install` (a popup will appear)
- Linux (Ubuntu/Debian): `sudo apt-get install git`

---

### Step 2 — Configure Git with your identity (one-time setup)

```bash
git config --global user.name "Md. Sharique Rasheed"
git config --global user.email "mr.sharique333@gmail.com"
```

Verify:
```bash
git config --global --list
# Should show: user.name=Md. Sharique Rasheed  and  user.email=mr.sharique333@gmail.com
```

---

### Step 3 — Create the GitHub repository

1. Go to https://github.com and log in (create an account if needed)
2. Click the **+** button (top right) → **New repository**
3. Fill in:
   - **Repository name:** `schema-migration-auditor`
   - **Description:** `PostgreSQL schema migration auditor — snapshot, diff, risk classify, rollback SQL, AI explanation`
   - **Visibility:** Public ← important for CV visibility
   - **Do NOT** check "Add a README file" (we have our own)
   - **Do NOT** check "Add .gitignore" (we have our own)
4. Click **Create repository**
5. GitHub shows you a page with setup instructions. **Copy the repository URL** — it looks like:
   `https://github.com/sharique-111/schema-migration-auditor.git`

---

### Step 4 — Prepare the project folder

Open a terminal and navigate to your project:

**Windows (Command Prompt or PowerShell):**
```cmd
cd D:\path\to\schema-migration-auditor
```

**Mac / Linux:**
```bash
cd /path/to/schema-migration-auditor
```

Make sure these files are in the root of the project folder:
- `build.gradle`
- `settings.gradle`
- `gradlew` (Linux/Mac) or `gradlew.bat` (Windows)
- `README.md` ← the user README (rename it if needed)
- `.gitignore`

> **Rename the developer README:**
> If your developer-facing README is also called `README.md`, rename it first:
> ```bash
> mv README.md README_DEV.md
> mv README_USER.md README.md   # or whatever you named the user README
> ```

---

### Step 5 — Initialise Git and make the first commit

```bash
# Initialise a new Git repository in this folder
git init

# Add the .gitignore FIRST — before staging anything else
# This ensures the build/ folder and .idea/ are never staged
git add .gitignore

# Now add everything else
git add .

# Check what is staged (verify build/ and .idea/ are NOT listed)
git status
# You should NOT see: build/, .gradle/, .idea/, *.class

# If you see files you don't want, check your .gitignore is in place
# then run: git rm -r --cached build/ .gradle/ .idea/

# Create the first commit
git commit -m "feat: initial commit — Schema Migration Auditor v1.0

- Spring Boot 3.2 + PostgreSQL 14 backend
- pg_catalog snapshot service (tables, columns, indexes, constraints as JSONB)
- DDL event trigger for automatic schema change capture
- Set-theory diff algorithm with 14 change type classifications
- SAFE/WARNING/DANGEROUS risk assessment
- Rollback SQL generation for all change types
- Claude AI integration for plain-English risk explanation
- Testcontainers integration tests against real PostgreSQL"
```

---

### Step 6 — Connect to GitHub and push

```bash
# Connect your local repo to the GitHub repo you created in Step 3
git remote add origin https://github.com/sharique-111/schema-migration-auditor.git

# Rename the default branch to 'main' (GitHub's standard)
git branch -M main

# Push to GitHub
git push -u origin main
```

**If prompted for credentials:**
- Username: your GitHub username
- Password: a GitHub Personal Access Token (NOT your GitHub password)

To create a token:
1. GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic)
2. Generate new token → check **repo** scope → copy the token
3. Use it as the password when Git prompts you

---

### Step 7 — Verify on GitHub

1. Go to `https://github.com/sharique-111/schema-migration-auditor`
2. You should see:
   - Your `README.md` rendered on the homepage
   - All source files in `src/`
   - `openapi.yml`, `build.gradle`, `.gitignore`
   - **Not present:** `build/`, `.gradle/`, `.idea/`

---

### Future commits (after code changes)

```bash
# See what changed
git status
git diff

# Stage and commit
git add .
git commit -m "fix: improve rollback SQL for VARCHAR type changes"

# Push
git push
```

---

---

## Part 2 — Deploy on Render.com

### Why Render.com (vs the other options)

| Option | Free tier | PostgreSQL included | Setup difficulty | CV impact |
|--------|-----------|--------------------|-----------------|----|
| Railway.app | Limited (sleeps) | Yes (add-on) | Easiest | Good |
| Fly.io | Yes (requires credit card) | Separate service | Medium | Good |
| **Render.com** | **Yes** | **Yes — free 90 days** | **Easy** | **Best** |
| Oracle Cloud Always Free | Yes (permanent) | Yes | Hard (Oracle UI is complex) | Most impressive but overkill |

**Render wins** because: free PostgreSQL is included, GitHub auto-deploy works out of the box,
zero credit card needed, and the deployed URL looks professional (`https://your-app.onrender.com`).

**One honest caveat:** Render's free web service **spins down after 15 minutes of inactivity**.
The first request after sleep takes ~30 seconds to wake. This is fine for portfolio demos —
just warn the interviewer "free tier, first request wakes the server."

---

### Step 1 — Add a Dockerfile to the project

Render needs to know how to build and run the app. Create this file in the project root:

**Dockerfile:**
```dockerfile
# Build stage — compile the Java app
FROM eclipse-temurin:17-jdk-alpine AS build
WORKDIR /app

# Copy Gradle wrapper and build files first (Docker caching — only re-downloads deps if these change)
COPY gradlew .
COPY gradle/ gradle/
COPY build.gradle .
COPY settings.gradle .

# Download dependencies (cached layer)
RUN chmod +x ./gradlew && ./gradlew dependencies --no-daemon 2>/dev/null || true

# Copy source and build
COPY src/ src/
RUN ./gradlew bootJar --no-daemon -x test

# Run stage — minimal image, no JDK overhead
FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

# Copy only the built JAR
COPY --from=build /app/build/libs/*.jar app.jar

# Expose the port the app listens on
EXPOSE 8069

# Run the app
ENTRYPOINT ["java", "-jar", "app.jar"]
```

Commit and push this file:
```bash
git add Dockerfile
git commit -m "deploy: add Dockerfile for Render.com deployment"
git push
```

---

### Step 2 — Create a Render account

1. Go to https://render.com
2. Click **Get Started for Free**
3. Sign up with your GitHub account (click "Sign up with GitHub")
4. Authorise Render to access your GitHub repositories

---

### Step 3 — Create the PostgreSQL database on Render

1. In the Render dashboard, click **New +** → **PostgreSQL**
2. Fill in:
   - **Name:** `schema-auditor-db`
   - **Region:** Singapore (closest to Kolkata)
   - **PostgreSQL version:** 14
   - **Plan:** Free
3. Click **Create Database**
4. Wait about 60 seconds for provisioning
5. Once ready, click on the database → scroll down to **Connections**
6. Copy the **Internal Database URL** — it looks like:
   `postgresql://schema_auditor_user:XXXXX@dpg-XXXXX-a/schema_auditor`
   
   Also note separately:
   - **Username**
   - **Password**
   - **Hostname** (internal)
   - **Database name**

> The **Internal URL** is used when app and database are on the same Render network (free tier).
> The **External URL** is for connecting from your local machine (DBeaver, psql).

---

### Step 4 — Create the Web Service on Render

1. Click **New +** → **Web Service**
2. Connect your GitHub account if not already done
3. Find and select `schema-migration-auditor` from the repository list
4. Click **Connect**
5. Fill in the configuration:

   | Field | Value |
   |-------|-------|
   | **Name** | `schema-migration-auditor` |
   | **Region** | Singapore |
   | **Branch** | `main` |
   | **Runtime** | Docker |
   | **Plan** | Free |

6. Scroll to **Environment Variables** and add these:

   | Key | Value |
   |-----|-------|
   | `SPRING_DATASOURCE_URL` | `jdbc:postgresql://[hostname from Step 3]:5432/[database name]` |
   | `SPRING_DATASOURCE_USERNAME` | username from Step 3 |
   | `SPRING_DATASOURCE_PASSWORD` | password from Step 3 |
   | `CLAUDE_API_KEY` | your Claude API key (or leave blank — AI just returns null) |

   > **How to build the SPRING_DATASOURCE_URL:**
   > Take the Internal Database URL from Step 3:
   > `postgresql://user:pass@dpg-xxx-a/dbname`
   > Convert it to JDBC format:
   > `jdbc:postgresql://dpg-xxx-a.oregon-postgres.render.com/dbname`
   > (replace `postgresql://user:pass@` with `jdbc:postgresql://` and remove credentials)

7. Click **Create Web Service**

---

### Step 5 — Watch the deploy

Render shows a live build log. You'll see:
```
==> Cloning from https://github.com/sharique-111/schema-migration-auditor
==> Building Docker image
==> Running: ./gradlew bootJar
==> Starting service
```

The first deploy takes 5–10 minutes (downloading Java, building the JAR).

When you see:
```
Your service is live 🎉
```

Your app is at: `https://schema-migration-auditor.onrender.com`

---

### Step 6 — Verify the deployment

```bash
curl https://schema-migration-auditor.onrender.com/actuator/health
# Expected: {"status":"UP","components":{"db":{"status":"UP"}}}
```

If the DB status is UP, Flyway has run the migrations and the DDL trigger is installed.

Test the full workflow:
```bash
# Take a snapshot
curl -s -X POST https://schema-migration-auditor.onrender.com/api/schemas/snapshot \
  -H "Content-Type: application/json" \
  -d '{"label": "deploy-test"}' | python3 -m json.tool
```

---

### Step 7 — Auto-deploy on every push

Render automatically redeploys when you push to `main`. No action needed — it's enabled by default.

```bash
# Make a change, push, and Render redeploys automatically
git add .
git commit -m "fix: something"
git push
# Render detects the push and starts a new build within ~30 seconds
```

---

### Troubleshooting

**Build fails with "permission denied ./gradlew":**
```bash
# Fix locally and push
git update-index --chmod=+x gradlew
git commit -m "fix: make gradlew executable"
git push
```

**App starts but health check shows DB DOWN:**
- Double-check the `SPRING_DATASOURCE_URL` — it must start with `jdbc:postgresql://`
- Verify you used the **Internal** hostname, not External
- Check the Render logs for the specific connection error

**First request is very slow (30+ seconds):**
- Normal for free tier — the service is waking from sleep
- Subsequent requests are fast

**DDL trigger installation fails on Render PostgreSQL:**
- Render's free PostgreSQL may not grant DDL trigger permissions
- The app still works — snapshots and diffs function fully without the trigger
- The trigger is a bonus feature; the core product is snapshot + diff

---

### Add the live URL to your GitHub README

Edit `README.md` to add a live demo badge at the top:

```markdown
[![Live Demo](https://img.shields.io/badge/Live%20Demo-Render-blue)](https://schema-migration-auditor.onrender.com/actuator/health)
```

Push the change:
```bash
git add README.md
git commit -m "docs: add live demo link"
git push
```

---

### Your CV now has

- **GitHub link:** `github.com/sharique-111/schema-migration-auditor`
- **Live demo:** `schema-migration-auditor.onrender.com`
- **Swagger docs:** Import `openapi.yml` → `editor.swagger.io`

An interviewer can hit your live API from their browser during the interview.
