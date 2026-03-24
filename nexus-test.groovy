pipeline {
    agent any

    parameters {
        string(name: 'REPO_URL', defaultValue: 'https://github.com/Souvik3030/nodejs.git')
        choice(name: 'BRANCH', choices: ['main', 'develop'])
    }

    environment {
        VERSION = "1.0.${BUILD_NUMBER}"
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

        stage('Package Build') {
            steps {
                sh '''
                mkdir -p build
                cp -r config.js index.js node_modules package-lock.json package.json build/
                zip -r app-${VERSION}.zip build/
                '''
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
                    curl -u \$NEXUS_USER:\$NEXUS_PASS \
                    --upload-file app-${VERSION}.zip \
                    http://nexus:8081/repository/web-builds/app-${VERSION}.zip
                    """
                }
            }
        }
        stage('Verify Artifact from Nexus') {
            steps {
                sh """
                echo "Downloading artifact from Nexus for verification..."

                curl -O http://nexus:8081/repository/web-builds/app-${VERSION}.zip

                echo "Checking file..."

                ls -lh app-${VERSION}.zip
                """
            }
}
    }

    post {
        always {
            cleanWs()
        }
    }
}