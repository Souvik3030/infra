pipeline {
    agent any

    parameters {
        string(name: 'REPO_URL', defaultValue: 'https://github.com/Souvik3030/nodejs.git')
        choice(name: 'BRANCH', choices: ['main', 'develop'])
        choice(name: 'ENV', choices: ['test', 'prod'])
    }

    environment {
        VERSION = "1.0.${BUILD_NUMBER}"
        NEXUS_REPO = "${params.ENV == 'prod' ? 'prod-builds' : 'test-builds'}"
    }

    stages {

        stage('Clone Repository') {
            steps {
                git branch: params.BRANCH, url: params.REPO_URL
            }
        }

        stage('Detect Project Type') {
            steps {
                script {
                    if (fileExists('package.json')) {
                        env.PROJECT_TYPE = "node"
                    } else {
                        env.PROJECT_TYPE = "unknown"
                    }
                }
            }
        }

        stage('Install Dependencies') {
            when { expression { env.PROJECT_TYPE == 'node' } }
            steps {
                sh 'npm install'
            }
        }

        stage('Trivy Secret Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    sh 'trivy fs . --scanners secret --severity HIGH,CRITICAL'
                }
            }
        }

        stage('Trivy Vulnerability Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    sh 'trivy fs . --scanners vuln --severity HIGH,CRITICAL'
                }
            }
        }

        stage('Quality Gate') {
            when { expression { params.ENV == 'prod' } }
            steps {
                script {
                    if (currentBuild.result == 'UNSTABLE') {
                        error("Trivy scan found issues — blocking prod deployment!")
                    }
                }
            }
        }

        // BUG 1 FIX: single quotes ''' can't access Groovy vars like ${VERSION} or ${params.ENV}
        // Use """ with #!/bin/bash shebang to fix "Bad substitution" error
        stage('Package Build') {
            steps {
                sh """
                #!/bin/bash
                mkdir -p build
                cp -r config.js index.js node_modules package-lock.json package.json build/
                zip -r app-${VERSION}-${params.ENV}.zip build/
                """
            }
        }

        stage('Upload to Nexus') {
            steps {
                withCredentials([usernamePassword(
                    credentialsId: 'nexus-creds',
                    usernameVariable: 'NEXUS_USER',
                    passwordVariable: 'NEXUS_PASS'
                )]) {
                    sh """
                    #!/bin/bash
                    curl -u \$NEXUS_USER:\$NEXUS_PASS \\
                      -H "Content-Type: application/octet-stream" \\
                      --upload-file app-${VERSION}-${params.ENV}.zip \\
                      http://nexus:8081/repository/${NEXUS_REPO}/app-${VERSION}-${params.ENV}.zip
                    """
                }
            }
        }

        // BUG 2 FIX: was using hardcoded 'web-builds' repo instead of dynamic ${NEXUS_REPO}
        // BUG 3 FIX: added #!/bin/bash shebang to avoid "Bad substitution" like Package Build
        stage('Verify Artifact from Nexus') {
            steps {
                sh """
                #!/bin/bash
                echo "Verifying artifact for environment: ${params.ENV}"
                curl -O http://nexus:8081/repository/${NEXUS_REPO}/app-${VERSION}-${params.ENV}.zip
                echo "Checking file..."
                ls -lh app-${VERSION}-${params.ENV}.zip
                """
            }
        }
    }

    post {
        always {
            cleanWs()
        }
        success {
            echo "Build ${VERSION} deployed to ${params.ENV} successfully"
        }
        failure {
            echo "Build failed for ${params.ENV} environment"
        }
    }
}