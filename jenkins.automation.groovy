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
    // This stage sets clean plain-text description visible in build history
    // ──────────────────────────────────────────────────────────────
    stages {
        stage('Set Build Description') {
            steps {
                script {
                    // Extract repo name for key & description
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

        stage('Clone Repository') {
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

        stage('Create .env File (if provided)') {
            when { expression { params.ENV_FILE_CONTENT?.trim() } }
            steps {
                echo "Creating .env file from parameter..."
                writeFile file: '.env', text: params.ENV_FILE_CONTENT.trim()
                sh 'echo ".env file created successfully"'
            }
        }

        stage('Install & Build') {
            steps {
                sh 'npm ci'
                sh 'npm run build'
            }
        }

        stage('SonarQube Analysis') {
            steps {
                script {
                    // Use repo name as unique SonarQube project key
                    def sonarProjectKey = env.REPO_NAME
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
                                -Dsonar.javascript.lcov.reportPaths=coverage/lcov.info # remove if no coverage yet
                        """
                    }
                }
            }
        }

        stage('Make All Paths Relative (./)') {
            steps {
                sh '''
                    sed -i 's|src="/|src="./|g' dist/index.html
                    sed -i 's|href="/|href="./|g' dist/index.html
                '''
            }
        }

        stage('Deploy to Hostinger') {
            steps {
                script {
                    def repoName = env.REPO_NAME
                    def deployPath = (params.DEPLOY_TYPE == 'stable') ? repoName : findOrCreatePreviewPath(repoName)
                    env.DEPLOY_PATH = deployPath
                    env.LIVE_URL = "https://myemirateshome.com/jenkins-automation/${deployPath}/"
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

    post {
        success {
            script {
                echo ""
                echo "═══════════════════════════════════════════════════════════════"
                if (params.DEPLOY_TYPE == 'stable') {
                    echo " STABLE DEPLOYMENT (always overwrites)"
                } else {
                    echo " PREVIEW DEPLOYMENT (reuses & overwrites latest preview folder)"
                }
                echo ""
                echo " → ${env.LIVE_URL}"
                echo ""
                echo "═══════════════════════════════════════════════════════════════"
                echo ""
                echo "🎯 SONARQUBE ANALYSIS COMPLETE!"
                echo "ANALYSIS SUCCESSFUL - View full results here:"
                echo "https://sonarqube.automation.vortexwebre.com/dashboard?id=${env.REPO_NAME}"
                echo "═══════════════════════════════════════════════════════════════"
                archiveArtifacts artifacts: "current-preview-folder.txt", allowEmptyArchive: true
            }
        }
        failure {
            echo "Deployment failed – check the logs above"
        }
        always {
            cleanWs()
        }
    }
}

// Persistent preview folder tracking
def findOrCreatePreviewPath(String repoName) {
    def trackingDir = "/var/jenkins_home/preview-tracking"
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

    def timestamp = new Date().format("yyyyMMdd-HHmmss")
    def chars = ('a'..'z') + ('0'..'9')
    def randomSuffix = (1..10).collect { chars[new Random().nextInt(chars.size())] }.join('')

    def newPath = "${repoName}-preview-${timestamp}-${randomSuffix}"

    echo "Creating new preview folder: ${newPath}"

    writeFile file: trackingFile, text: newPath

    return newPath
}
