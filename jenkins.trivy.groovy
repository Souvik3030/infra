pipeline {
    agent any

    parameters {
        string(
            name: 'GIT_REPO_URL',
            defaultValue: 'https://github.com/VortexWeb-Dev/gi-management-dashboard-v2.git',
            description: 'GitHub repository URL'
        )
        text(
            name: 'ENV_FILE_CONTENT',
            defaultValue: '',
            description: 'Paste the full .env file content here (multi-line). Leave empty if not needed.'
        )
        choice(
            name: 'DEPLOY_TYPE',
            choices: ['preview', 'stable'],
            description: '''preview = smart overwrite of latest preview folder (or new random if none)
stable = always overwrite the clean repo-name folder'''
        )
    }

    // ──────────────────────────────────────────────────────────────
    // Trivy scan results stored here and used in post summary
    // ──────────────────────────────────────────────────────────────
    environment {
        TRIVY_SECRET_STATUS = '⚠️ NOT RUN'
        TRIVY_SECRET_OUTPUT = 'No data'
        TRIVY_VULN_STATUS   = '⚠️ NOT RUN'
        TRIVY_VULN_OUTPUT   = 'No data'
        SONAR_DASHBOARD_URL = "https://sonarqube.automation.vortexwebre.com/dashboard?id=${env.REPO_NAME}"
    }

    stages {

        // ──────────────────────────────────────────────────────────────
        stage('Set Build Description') {
        // ──────────────────────────────────────────────────────────────
            steps {
                script {
                    def repoName = params.GIT_REPO_URL.tokenize('/')[-1]
                                 .replace('.git', '')
                                 .toLowerCase()
                                 .replaceAll('[^a-z0-9-]', '-')

                    env.REPO_NAME = repoName

                    currentBuild.description = """
Repo: ${params.GIT_REPO_URL}
Branch: main
Deploy Type: ${params.DEPLOY_TYPE}
Target Folder: ${env.DEPLOY_DIR ?: 'N/A'}
Live URL: https://myemirateshome.com/jenkins-automation/${env.DEPLOY_DIR ?: 'N/A'}/
SonarQube Project: ${env.REPO_NAME}
                    """.stripIndent()
                }
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('Clone Repository') {
        // ──────────────────────────────────────────────────────────────
            steps {
                script {
                    def repoName = params.GIT_REPO_URL.tokenize('/')[-1]
                                 .replace('.git', '')
                                 .toLowerCase()
                                 .replaceAll('[^a-z0-9-]', '-')

                    env.REPO_NAME = repoName

                    if (params.DEPLOY_TYPE == 'stable') {
                        env.DEPLOY_DIR = repoName
                    } else {
                        env.DEPLOY_DIR = findOrCreatePreviewPath(repoName)
                    }
                }

                echo "Cloning ${params.GIT_REPO_URL} → main"
                echo "Deploy type: ${params.DEPLOY_TYPE}"
                echo "Target folder: ${env.DEPLOY_DIR}"

                git branch: 'main',
                    credentialsId: 'github-token',
                    url: params.GIT_REPO_URL
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('Create .env File (if provided)') {
        // ──────────────────────────────────────────────────────────────
            when { expression { params.ENV_FILE_CONTENT?.trim() } }
            steps {
                echo "Creating .env file from parameter..."
                writeFile file: '.env', text: params.ENV_FILE_CONTENT.trim()
                sh 'echo ".env file created successfully"'
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('Install & Build') {
        // ──────────────────────────────────────────────────────────────
            steps {
                sh 'npm ci'
                sh 'npm run build'
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('SonarQube Analysis') {
        // ──────────────────────────────────────────────────────────────
            steps {
                script {
                    def sonarProjectKey  = env.REPO_NAME
                    def sonarProjectName = env.REPO_NAME.replaceAll('-', ' ').capitalize()

                    withSonarQubeEnv('SonarQube') {
                        def scannerHome = tool 'sonar-scanner'
                        sh """
                            ${scannerHome}/bin/sonar-scanner \
                                -Dsonar.projectKey=${sonarProjectKey} \
                                -Dsonar.projectName="${sonarProjectName}" \
                                -Dsonar.projectVersion=1.0 \
                                -Dsonar.sources=. \
                                -Dsonar.exclusions=node_modules/**,dist/**,build/**,coverage/** \
                                -Dsonar.sourceEncoding=UTF-8 \
                                -Dsonar.javascript.lcov.reportPaths=coverage/lcov.info
                        """
                    }
                }
            }
        }

        // ──────────────────────────────────────────────────────────────
        // ✅ NEW: Trivy — Secret Scan
        // Catches: hardcoded API keys, tokens, DB passwords
        // committed anywhere in source code or config files.
        // Uses catchError so pipeline NEVER stops here.
        // ──────────────────────────────────────────────────────────────
        stage('Trivy — Secret Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    script {
                        // Run scan and capture exit code separately
                        def exitCode = sh(
                            script: '''
                                trivy fs . \
                                  --scanners secret \
                                  --severity HIGH,CRITICAL \
                                  --exit-code 1 \
                                  --format table \
                                  --ignorefile .trivyignore \
                                  --timeout 5m 2>&1
                            ''',
                            returnStatus: true
                        )

                        // Capture human-readable output for notification
                        def output = sh(
                            script: '''
                                trivy fs . \
                                  --scanners secret \
                                  --severity HIGH,CRITICAL \
                                  --format table \
                                  --ignorefile .trivyignore \
                                  --timeout 5m 2>&1 || true
                            ''',
                            returnStdout: true
                        ).trim()

                        if (exitCode != 0) {
                            env.TRIVY_SECRET_STATUS = '❌ FAILED — Secrets found in codebase'
                            env.TRIVY_SECRET_OUTPUT = output
                            echo "⚠️  Trivy found secrets — pipeline will continue and deploy anyway"
                        } else {
                            env.TRIVY_SECRET_STATUS = '✅ PASSED'
                            env.TRIVY_SECRET_OUTPUT = 'No secrets found in codebase'
                            echo "✅ Trivy secret scan passed"
                        }
                    }
                }
            }
        }

        // ──────────────────────────────────────────────────────────────
        // ✅ NEW: Trivy — Dependency CVE Scan
        // Catches: known CVEs in npm packages (package-lock.json / node_modules)
        // e.g. vulnerable axios, lodash, webpack versions etc.
        // Uses catchError so pipeline NEVER stops here.
        // ──────────────────────────────────────────────────────────────
        stage('Trivy — Dependency CVE Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    script {
                        def exitCode = sh(
                            script: '''
                                trivy fs . \
                                  --scanners vuln \
                                  --severity HIGH,CRITICAL \
                                  --exit-code 1 \
                                  --format table \
                                  --ignorefile .trivyignore \
                                  --timeout 5m 2>&1
                            ''',
                            returnStatus: true
                        )

                        def output = sh(
                            script: '''
                                trivy fs . \
                                  --scanners vuln \
                                  --severity HIGH,CRITICAL \
                                  --format table \
                                  --ignorefile .trivyignore \
                                  --timeout 5m 2>&1 || true
                            ''',
                            returnStdout: true
                        ).trim()

                        if (exitCode != 0) {
                            env.TRIVY_VULN_STATUS = '❌ FAILED — Vulnerable packages found'
                            env.TRIVY_VULN_OUTPUT = output
                            echo "⚠️  Trivy found CVEs — pipeline will continue and deploy anyway"
                        } else {
                            env.TRIVY_VULN_STATUS = '✅ PASSED'
                            env.TRIVY_VULN_OUTPUT = 'No vulnerable dependencies found'
                            echo "✅ Trivy CVE scan passed"
                        }
                    }
                }
            }
            post {
                always {
                    // ✅ Always generate full JSON + HTML reports
                    // accessible from Jenkins build artifacts
                    sh '''
                        trivy fs . \
                          --scanners vuln,secret \
                          --format json \
                          --output trivy-report.json . \
                          --timeout 5m || true

                        trivy fs . \
                          --scanners vuln,secret \
                          --format template \
                          --template "@contrib/html.tpl" \
                          --output trivy-report.html . \
                          --timeout 5m || true
                    '''
                    archiveArtifacts artifacts: 'trivy-report.*',
                                     allowEmptyArchive: true
                }
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('Make All Paths Relative (./)') {
        // ──────────────────────────────────────────────────────────────
            steps {
                sh '''
                    sed -i 's|src="/|src="./|g' dist/index.html
                    sed -i 's|href="/|href="./|g' dist/index.html
                '''
            }
        }

        // ──────────────────────────────────────────────────────────────
        stage('Deploy to Hostinger') {
        // ──────────────────────────────────────────────────────────────
        // Always deploys — even if Trivy or SonarQube found issues
            steps {
                script {
                    def repoName   = env.REPO_NAME
                    def deployPath = (params.DEPLOY_TYPE == 'stable') ? repoName : findOrCreatePreviewPath(repoName)
                    env.DEPLOY_PATH = deployPath
                    env.LIVE_URL    = "https://myemirateshome.com/jenkins-automation/${deployPath}/"
                    echo "Deploy type: ${params.DEPLOY_TYPE}"
                    echo "Deploying to → ${env.LIVE_URL}"
                    step([
                        $class: 'BapFtpPublisherPlugin',
                        publishers: [[
                            configName: 'Hostinger',
                            verbose: true,
                            transfers: [[
                                sourceFiles: 'dist/**/*',
                                removePrefix: 'dist',
                                remoteDirectory: "${env.DEPLOY_PATH}",
                                flatten: false,
                                cleanRemote: true
                            ]]
                        ]]
                    ])
                }
            }
        }
    }

    // ──────────────────────────────────────────────────────────────
    post {
    // ──────────────────────────────────────────────────────────────
        success {
            script {
                // Set defaults in case stages were skipped
                if (!env.TRIVY_SECRET_STATUS) env.TRIVY_SECRET_STATUS = '⚠️ NOT RUN'
                if (!env.TRIVY_SECRET_OUTPUT) env.TRIVY_SECRET_OUTPUT = 'No data'
                if (!env.TRIVY_VULN_STATUS)   env.TRIVY_VULN_STATUS   = '⚠️ NOT RUN'
                if (!env.TRIVY_VULN_OUTPUT)   env.TRIVY_VULN_OUTPUT   = 'No data'

                echo ""
                echo "═══════════════════════════════════════════════════════════════"
                if (params.DEPLOY_TYPE == 'stable') {
                    echo " ✅ STABLE DEPLOYMENT (always overwrites)"
                } else {
                    echo " ✅ PREVIEW DEPLOYMENT (reuses & overwrites latest preview folder)"
                }
                echo ""
                echo " 🌐 LIVE URL"
                echo " → ${env.LIVE_URL}"
                echo ""
                echo "═══════════════════════════════════════════════════════════════"
                echo ""
                echo " 🔍 SONARQUBE ANALYSIS"
                echo " → https://sonarqube.automation.vortexwebre.com/dashboard?id=${env.REPO_NAME}"
                echo ""
                echo "═══════════════════════════════════════════════════════════════"
                echo ""
                echo " 🔒 TRIVY — SECRET SCAN"
                echo " Status  : ${env.TRIVY_SECRET_STATUS}"
                echo " Details : ${env.TRIVY_SECRET_OUTPUT}"
                echo ""
                echo " 🛡️  TRIVY — CVE / DEPENDENCY SCAN"
                echo " Status  : ${env.TRIVY_VULN_STATUS}"
                echo " Details : ${env.TRIVY_VULN_OUTPUT}"
                echo ""
                echo " 📄 Full Trivy Report"
                echo " → ${env.BUILD_URL}artifact/trivy-report.html"
                echo ""
                echo "═══════════════════════════════════════════════════════════════"

                archiveArtifacts artifacts: "current-preview-folder.txt",
                                 allowEmptyArchive: true
            }
        }

        failure {
            script {
                if (!env.TRIVY_SECRET_STATUS) env.TRIVY_SECRET_STATUS = '⚠️ NOT RUN'
                if (!env.TRIVY_VULN_STATUS)   env.TRIVY_VULN_STATUS   = '⚠️ NOT RUN'

                echo "═══════════════════════════════════════════════════════════════"
                echo " ❌ DEPLOYMENT FAILED — Check logs above"
                echo ""
                echo " 🔒 Trivy Secret Scan : ${env.TRIVY_SECRET_STATUS}"
                echo " 🛡️  Trivy CVE Scan    : ${env.TRIVY_VULN_STATUS}"
                echo ""
                echo " 🔍 SonarQube"
                echo " → https://sonarqube.automation.vortexwebre.com/dashboard?id=${env.REPO_NAME}"
                echo "═══════════════════════════════════════════════════════════════"
            }
        }

        always {
            cleanWs()
        }
    }
}

// ──────────────────────────────────────────────────────────────
// Persistent preview folder tracking (unchanged from original)
// ──────────────────────────────────────────────────────────────
def findOrCreatePreviewPath(String repoName) {
    def trackingDir  = "/var/jenkins_home/preview-tracking"
    def trackingFile = "${trackingDir}/${repoName}-preview.txt"

    sh "mkdir -p ${trackingDir} || true"

    def currentPath = null
    if (fileExists(trackingFile)) {
        currentPath = readFile(trackingFile).trim()
        if (currentPath && currentPath.startsWith(repoName)) {
            echo "Reusing tracked preview folder: ${currentPath}"
            return currentPath
        }
    }

    def timestamp    = new Date().format("yyyyMMdd-HHmmss")
    def chars        = ('a'..'z') + ('0'..'9')
    def randomSuffix = (1..10).collect { chars[new Random().nextInt(chars.size())] }.join('')
    def newPath      = "${repoName}-preview-${timestamp}-${randomSuffix}"

    echo "Creating new preview folder: ${newPath}"
    writeFile file: trackingFile, text: newPath

    return newPath
}
